#!/usr/bin/env python3
"""
DocuSnap Local Offline OCR Server (Zero pip dependencies)
- Serves static PWA files from this directory on http://127.0.0.1:8080
- POST /api/ocr      -> Runs Tesseract OCR, reconstructs paragraphs & table rows/columns,
                        auto-detects best format (excel | word | pdf) and doc type hint
- POST /api/ocr-pdf  -> Generates a real searchable PDF (image + selectable text layer)
- GET  /api/health   -> Reports Tesseract availability, version, and languages
"""

import base64
import csv
import io
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
from http import HTTPStatus
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
HOST = "127.0.0.1"
PORT = int(os.environ.get("PORT", "8080"))
MAX_BODY_BYTES = 25 * 1024 * 1024  # 25 MB


def find_tesseract():
    return shutil.which("tesseract")


def find_tessdata_dir():
    prefix = os.environ.get("PREFIX", "")
    candidates = [
        os.environ.get("TESSDATA_PREFIX", ""),
        os.path.join(prefix, "share", "tessdata") if prefix else "",
        "/usr/share/tessdata",
    ]
    for c in candidates:
        if c and os.path.isdir(c):
            return c
    return None


def get_tesseract_info():
    exe = find_tesseract()
    if not exe:
        return {"available": False, "version": None, "langs": []}
    tessdata_dir = find_tessdata_dir()
    base_cmd = [exe] + (["--tessdata-dir", tessdata_dir] if tessdata_dir else [])
    version = None
    langs = []
    try:
        out = subprocess.run([exe, "--version"], capture_output=True, text=True, timeout=5)
        first = (out.stdout or out.stderr).strip().splitlines()
        if first:
            version = first[0]
    except Exception:
        pass
    try:
        out = subprocess.run(base_cmd + ["--list-langs"], capture_output=True, text=True, timeout=5)
        lines = [ln.strip() for ln in (out.stdout or "").splitlines() if ln.strip()]
        langs = [ln for ln in lines if not ln.lower().startswith("list of available")]
    except Exception:
        pass
    return {"available": bool(version and "tesseract" in version.lower()), "version": version, "langs": langs}


def decode_data_url(data_url: str):
    if not data_url:
        raise ValueError("Missing image data.")
    if data_url.startswith("data:"):
        header, _, b64 = data_url.partition(",")
        ext = ".jpg"
        if "png" in header:
            ext = ".png"
        elif "webp" in header:
            ext = ".webp"
        elif "bmp" in header:
            ext = ".bmp"
        elif "tiff" in header:
            ext = ".tif"
        raw = base64.b64decode(b64)
    else:
        ext = ".jpg"
        raw = base64.b64decode(data_url)
    return raw, ext


def parse_tsv_words(tsv_text: str):
    words = []
    reader = csv.DictReader(io.StringIO(tsv_text), delimiter="\t")
    for row in reader:
        try:
            level = int(row.get("level", "0"))
            conf = float(row.get("conf", "-1"))
            text = (row.get("text") or "").strip()
            if level != 5 or not text or conf < 0:
                continue
            words.append({
                "text": text,
                "left": int(row["left"]),
                "top": int(row["top"]),
                "width": int(row["width"]),
                "height": int(row["height"]),
                "conf": conf,
                "block": int(row.get("block_num", 0)),
                "par": int(row.get("par_num", 0)),
                "line": int(row.get("line_num", 0)),
            })
        except (ValueError, KeyError):
            continue
    return words


def group_visual_rows(words):
    if not words:
        return [], 16.0
    heights = [w["height"] for w in words if w["height"] > 2]
    med_h = statistics.median(heights) if heights else 16.0
    tol = max(6.0, med_h * 0.58)

    sorted_words = sorted(words, key=lambda w: (w["top"] + w["height"] / 2, w["left"]))
    rows = []
    for w in sorted_words:
        cy = w["top"] + w["height"] / 2
        if not rows or abs(cy - rows[-1]["cy"]) > tol:
            rows.append({"cy": cy, "words": [w]})
        else:
            r = rows[-1]
            r["words"].append(w)
            r["cy"] = statistics.mean(x["top"] + x["height"] / 2 for x in r["words"])

    for r in rows:
        r["words"].sort(key=lambda w: w["left"])
    return rows, med_h


def build_table_from_rows(rows, med_h):
    if not rows:
        return [], 0

    # Estimate typical inter-word gap
    all_gaps = []
    for r in rows:
        ws = r["words"]
        for i in range(len(ws) - 1):
            gap = ws[i + 1]["left"] - (ws[i]["left"] + ws[i]["width"])
            if gap > 0:
                all_gaps.append(gap)
    med_gap = statistics.median(all_gaps) if all_gaps else med_h * 0.4
    cell_gap_thresh = max(med_h * 1.45, med_gap * 2.35, 18.0)

    # Split each visual row into cell spans
    raw_cells_per_row = []
    for r in rows:
        ws = r["words"]
        cells = []
        cur = [ws[0]]
        for i in range(len(ws) - 1):
            gap = ws[i + 1]["left"] - (ws[i]["left"] + ws[i]["width"])
            if gap > cell_gap_thresh:
                cells.append({
                    "left": cur[0]["left"],
                    "right": cur[-1]["left"] + cur[-1]["width"],
                    "text": " ".join(x["text"] for x in cur),
                })
                cur = [ws[i + 1]]
            else:
                cur.append(ws[i + 1])
        cells.append({
            "left": cur[0]["left"],
            "right": cur[-1]["left"] + cur[-1]["width"],
            "text": " ".join(x["text"] for x in cur),
        })
        raw_cells_per_row.append(cells)

    # If rows have multiple cells, cluster column start positions
    multi_rows = [rc for rc in raw_cells_per_row if len(rc) >= 2]
    if not multi_rows:
        return [[rc[0]["text"]] for rc in raw_cells_per_row], 1

    # Cluster left coordinates of cells across multi-cell rows
    lefts = sorted(c["left"] for rc in multi_rows for c in rc)
    col_tol = max(med_h * 2.0, 28.0)
    col_centers = []
    for lx in lefts:
        if not col_centers or abs(lx - col_centers[-1]["mean"]) > col_tol:
            col_centers.append({"vals": [lx], "mean": lx})
        else:
            col_centers[-1]["vals"].append(lx)
            col_centers[-1]["mean"] = statistics.mean(col_centers[-1]["vals"])

    # Keep clusters with support from at least 1 row; cap columns at 12
    col_anchors = [c["mean"] for c in col_centers][:12]
    num_cols = max(1, len(col_anchors))

    table = []
    for rc in raw_cells_per_row:
        row_out = [""] * num_cols
        for cell in rc:
            # Find nearest column anchor
            best_idx = min(range(num_cols), key=lambda i: abs(cell["left"] - col_anchors[i]))
            if row_out[best_idx]:
                row_out[best_idx] += " " + cell["text"]
            else:
                row_out[best_idx] = cell["text"]
        table.append(row_out)

    return table, num_cols


def build_paragraphs(words):
    grouped = {}
    for w in words:
        key = (w["block"], w["par"])
        grouped.setdefault(key, {}).setdefault(w["line"], []).append(w)

    paragraphs = []
    for key in sorted(grouped.keys()):
        lines_map = grouped[key]
        lines = []
        for lnum in sorted(lines_map.keys()):
            ws = sorted(lines_map[lnum], key=lambda x: x["left"])
            lines.append(" ".join(x["text"] for x in ws))
        para = " ".join(ln.strip() for ln in lines if ln.strip())
        if para:
            paragraphs.append(para)
    return paragraphs


def detect_doc_type(text: str):
    low = text.lower()
    if re.search(r"\bpurchase\s+order\b|\bp\.o\.\s*(?:no|#|number)?", low):
        return "PO"
    if re.search(r"\bpurchase\s+request\b|\bp\.r\.\s*(?:no|#|number)?", low):
        return "PR"
    if re.search(r"\baccomplishment\s+report\b|\bactivity\s+report\b|\backnowledg(?:e)?ment\s+receipt\b", low):
        return "AR"
    if re.search(r"\bofficial\s+receipt\b|\binvoice\b|\bsubtotal\b|\bvat\b|\btotal\s+due\b", low):
        return "Receipt / Invoice"
    if re.search(r"\bmemorandum\b|\bdear\s+|\bsincerely\b|\brespectfully\b|\bsubject\s*:", low):
        return "Memo / Letter"
    if re.search(r"\bprogress\s+report\b|\binspection\s+report\b|\bquarterly\s+report\b", low):
        return "Report"
    return "General Document"


def detect_best_format(words, rows, table, num_cols, paragraphs, full_text):
    if not words:
        return "pdf", "No clear text detected — best saved as PDF scan."

    total_rows = len(rows)
    multi_col_rows = sum(1 for r in table if sum(1 for c in r if c.strip()) >= 2)
    numeric_tokens = sum(1 for w in words if re.search(r"\d", w["text"]))
    currency_hits = len(re.findall(r"(?:₱|PHP|USD|\$|€|£|\d{1,3}(?:,\d{3})+\.\d{2}|\d+\.\d{2})", full_text, re.I))
    avg_words_per_line = (len(words) / total_rows) if total_rows else 0
    avg_words_per_para = (len(words) / len(paragraphs)) if paragraphs else 0
    long_paras = sum(1 for p in paragraphs if len(p.split()) >= 14)

    multi_ratio = (multi_col_rows / total_rows) if total_rows else 0
    num_ratio = (numeric_tokens / len(words)) if words else 0

    # Clear tabular structure -> Excel
    if (
        (multi_col_rows >= 3 and num_cols >= 2 and multi_ratio >= 0.40)
        or (multi_col_rows >= 2 and num_cols >= 3 and (num_ratio >= 0.16 or currency_hits >= 2))
        or (currency_hits >= 4 and multi_col_rows >= 2)
    ):
        return (
            "excel",
            f"Detected tabular layout ({multi_col_rows} multi-column rows across {num_cols} columns"
            + (f", {currency_hits} amounts" if currency_hits else "")
            + ") — best as editable Excel / CSV."
        )

    # Clear narrative / prose text -> Word
    if long_paras >= 1 or (avg_words_per_line >= 6.5 and num_ratio < 0.20 and multi_ratio < 0.35):
        return (
            "word",
            f"Detected text/paragraph layout ({len(paragraphs)} paragraph(s), {len(words)} words) — best as editable Word (.doc)."
        )

    # Mixed / Official form / Short scan -> PDF
    return (
        "pdf",
        f"Detected form or mixed layout ({total_rows} lines, {num_cols} col(s)) — best as searchable PDF."
    )


def run_ocr(raw_bytes: bytes, ext: str, psm: int = 3):
    exe = find_tesseract()
    if not exe:
        raise RuntimeError("Tesseract OCR is not installed on this device.")
    tessdata_dir = find_tessdata_dir()
    tess_args = ["--tessdata-dir", tessdata_dir] if tessdata_dir else []

    with tempfile.TemporaryDirectory() as tmpdir:
        img_path = Path(tmpdir) / f"input{ext}"
        img_path.write_bytes(raw_bytes)

        # TSV gives text + exact coordinates
        proc = subprocess.run(
            [exe, *tess_args, str(img_path), "stdout", "--psm", str(psm), "tsv"],
            capture_output=True,
            text=True,
            timeout=60,
        )
        if proc.returncode != 0:
            err = (proc.stderr or proc.stdout or "Tesseract failed").strip()
            raise RuntimeError(err[:300])

        words = parse_tsv_words(proc.stdout)
        rows, med_h = group_visual_rows(words)
        table, num_cols = build_table_from_rows(rows, med_h)
        paragraphs = build_paragraphs(words)
        full_text = "\n\n".join(paragraphs) if paragraphs else "\n".join(
            " ".join(w["text"] for w in r["words"]) for r in rows
        )
        avg_conf = round(statistics.mean(w["conf"] for w in words), 1) if words else 0.0
        detected_format, reason = detect_best_format(words, rows, table, num_cols, paragraphs, full_text)
        detected_doc_type = detect_doc_type(full_text)

        return {
            "ok": True,
            "text": full_text,
            "paragraphs": paragraphs,
            "table": table,
            "detectedFormat": detected_format,
            "detectedDocType": detected_doc_type,
            "reason": reason,
            "confidence": avg_conf,
            "stats": {
                "words": len(words),
                "lines": len(rows),
                "paragraphs": len(paragraphs),
                "tableRows": len(table),
                "tableCols": num_cols,
            },
        }


def run_ocr_searchable_pdf(raw_bytes: bytes, ext: str, psm: int = 3):
    exe = find_tesseract()
    if not exe:
        raise RuntimeError("Tesseract OCR is not installed on this device.")
    tessdata_dir = find_tessdata_dir()
    tess_args = ["--tessdata-dir", tessdata_dir] if tessdata_dir else []

    with tempfile.TemporaryDirectory() as tmpdir:
        img_path = Path(tmpdir) / f"input{ext}"
        out_base = Path(tmpdir) / "output"
        img_path.write_bytes(raw_bytes)

        proc = subprocess.run(
            [exe, *tess_args, str(img_path), str(out_base), "--psm", str(psm), "pdf"],
            capture_output=True,
            text=True,
            timeout=60,
        )
        pdf_path = Path(f"{out_base}.pdf")
        if proc.returncode != 0 or not pdf_path.exists():
            err = (proc.stderr or proc.stdout or "Failed to generate searchable PDF").strip()
            raise RuntimeError(err[:300])
        return pdf_path.read_bytes()


class DocuSnapHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(BASE_DIR), **kwargs)

    def log_message(self, fmt, *args):
        sys.stderr.write(f"[DocuSnap] {self.address_string()} - {fmt % args}\n")

    def _send_json(self, code: int, payload: dict):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self):
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0 or length > MAX_BODY_BYTES:
            raise ValueError("Invalid request body size.")
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        if self.path.split("?")[0] == "/api/health":
            info = get_tesseract_info()
            self._send_json(HTTPStatus.OK, {"ok": True, "ocr": info})
            return
        super().do_GET()

    def do_POST(self):
        path = self.path.split("?")[0]
        if path == "/api/ocr":
            try:
                data = self._read_json()
                raw_bytes, ext = decode_data_url(data.get("image", ""))
                psm = int(data.get("psm", 3))
                if psm not in (1, 3, 4, 6, 11, 12):
                    psm = 3
                result = run_ocr(raw_bytes, ext, psm=psm)
                self._send_json(HTTPStatus.OK, result)
            except Exception as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
            return

        if path == "/api/ocr-pdf":
            try:
                data = self._read_json()
                raw_bytes, ext = decode_data_url(data.get("image", ""))
                psm = int(data.get("psm", 3))
                if psm not in (1, 3, 4, 6, 11, 12):
                    psm = 3
                pdf_bytes = run_ocr_searchable_pdf(raw_bytes, ext, psm=psm)
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/pdf")
                self.send_header("Content-Length", str(len(pdf_bytes)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(pdf_bytes)
            except Exception as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": str(exc)})
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Unknown API endpoint"})


def main():
    info = get_tesseract_info()
    print(f"DocuSnap OCR Server starting on http://{HOST}:{PORT}")
    print(f"Tesseract OCR: {'READY (' + (info['version'] or 'unknown') + ')' if info['available'] else 'NOT FOUND'}")
    if info["langs"]:
        print(f"Languages: {', '.join(info['langs'])}")
    server = ThreadingHTTPServer((HOST, PORT), DocuSnapHandler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down...")
        server.server_close()


if __name__ == "__main__":
    main()
