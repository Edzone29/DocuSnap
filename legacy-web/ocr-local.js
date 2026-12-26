/* DocuSnap In-App Offline OCR Engine (tesseract.js WebAssembly + Layout Detector)
 * Runs 100% locally inside Android WebView / browser with ZERO server needed.
 */

(function () {
  'use strict';

  let workerPromise = null;

  function median(nums) {
    if (!nums.length) return 0;
    const sorted = nums.slice().sort((a, b) => a - b);
    const mid = Math.floor(sorted.length / 2);
    return sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
  }

  function mean(nums) {
    if (!nums.length) return 0;
    return nums.reduce((a, b) => a + b, 0) / nums.length;
  }

  function baseUrl() {
    // Resolve relative to current page (works for http://127.0.0.1:8080/ AND file:///android_asset/index.html)
    const href = window.location.href.split('#')[0].split('?')[0];
    return href.slice(0, href.lastIndexOf('/') + 1);
  }

  async function ensureWorker(onProgress) {
    if (!window.Tesseract || typeof window.Tesseract.createWorker !== 'function') {
      throw new Error('Local OCR library (tesseract.min.js) is not loaded.');
    }
    if (workerPromise) return workerPromise;

    const root = baseUrl() + 'vendor/tesseract/';
    workerPromise = window.Tesseract.createWorker('eng', 1, {
      workerPath: root + 'worker.min.js',
      corePath: root + 'tesseract-core.wasm.js',
      langPath: baseUrl() + 'vendor/tesseract',
      gzip: true,
      cacheMethod: 'none',
      workerBlobURL: false,
      logger: (msg) => {
        if (typeof onProgress === 'function' && msg) {
          const pct = typeof msg.progress === 'number' ? Math.round(msg.progress * 100) : null;
          onProgress(msg.status || 'processing', pct);
        }
      }
    }).catch((err) => {
      workerPromise = null;
      throw err;
    });

    return workerPromise;
  }

  function extractWordsFromData(data) {
    const out = [];
    if (data && Array.isArray(data.words) && data.words.length) {
      for (const w of data.words) {
        const text = String(w.text || '').trim();
        const conf = Number(w.confidence);
        const bb = w.bbox || {};
        if (!text || isNaN(bb.x0) || isNaN(bb.y0) || isNaN(bb.x1) || isNaN(bb.y1)) continue;
        if (conf < 0) continue;
        out.push({
          text,
          left: Math.round(bb.x0),
          top: Math.round(bb.y0),
          width: Math.max(1, Math.round(bb.x1 - bb.x0)),
          height: Math.max(1, Math.round(bb.y1 - bb.y0)),
          conf: isNaN(conf) ? 0 : conf
        });
      }
      return out;
    }

    // Fallback: parse TSV if present
    if (data && typeof data.tsv === 'string' && data.tsv.trim()) {
      const lines = data.tsv.split(/\r?\n/);
      const hdr = (lines[0] || '').split('\t');
      const idx = (k) => hdr.indexOf(k);
      const iLevel = idx('level'), iConf = idx('conf'), iText = idx('text');
      const iL = idx('left'), iT = idx('top'), iW = idx('width'), iH = idx('height');
      for (let i = 1; i < lines.length; i++) {
        const cols = lines[i].split('\t');
        if (Number(cols[iLevel]) !== 5) continue;
        const text = (cols[iText] || '').trim();
        const conf = Number(cols[iConf]);
        if (!text || conf < 0) continue;
        out.push({
          text,
          left: Number(cols[iL]) || 0,
          top: Number(cols[iT]) || 0,
          width: Math.max(1, Number(cols[iW]) || 1),
          height: Math.max(1, Number(cols[iH]) || 1),
          conf: isNaN(conf) ? 0 : conf
        });
      }
    }
    return out;
  }

  function groupVisualRows(words) {
    if (!words.length) return { rows: [], medH: 16 };
    const heights = words.map((w) => w.height).filter((h) => h > 2);
    const medH = heights.length ? median(heights) : 16;
    const tol = Math.max(6, medH * 0.58);

    const sorted = words.slice().sort((a, b) => (a.top + a.height / 2) - (b.top + b.height / 2) || a.left - b.left);
    const rows = [];
    for (const w of sorted) {
      const cy = w.top + w.height / 2;
      if (!rows.length || Math.abs(cy - rows[rows.length - 1].cy) > tol) {
        rows.push({ cy, words: [w] });
      } else {
        const r = rows[rows.length - 1];
        r.words.push(w);
        r.cy = mean(r.words.map((x) => x.top + x.height / 2));
      }
    }
    for (const r of rows) {
      r.words.sort((a, b) => a.left - b.left);
    }
    return { rows, medH };
  }

  function buildTableFromRows(rows, medH) {
    if (!rows.length) return { table: [], numCols: 0 };

    const gaps = [];
    for (const r of rows) {
      const ws = r.words;
      for (let i = 0; i < ws.length - 1; i++) {
        const g = ws[i + 1].left - (ws[i].left + ws[i].width);
        if (g > 0) gaps.push(g);
      }
    }
    const medGap = gaps.length ? median(gaps) : medH * 0.4;
    const thresh = Math.max(medH * 1.45, medGap * 2.35, 18);

    const rawCellsPerRow = rows.map((r) => {
      const ws = r.words;
      const cells = [];
      let cur = [ws[0]];
      for (let i = 0; i < ws.length - 1; i++) {
        const g = ws[i + 1].left - (ws[i].left + ws[i].width);
        if (g > thresh) {
          cells.push({
            left: cur[0].left,
            text: cur.map((x) => x.text).join(' ')
          });
          cur = [ws[i + 1]];
        } else {
          cur.push(ws[i + 1]);
        }
      }
      cells.push({ left: cur[0].left, text: cur.map((x) => x.text).join(' ') });
      return cells;
    });

    const multiRows = rawCellsPerRow.filter((rc) => rc.length >= 2);
    if (!multiRows.length) {
      return { table: rawCellsPerRow.map((rc) => [rc[0].text]), numCols: 1 };
    }

    const lefts = multiRows.flatMap((rc) => rc.map((c) => c.left)).sort((a, b) => a - b);
    const colTol = Math.max(medH * 2.0, 28);
    const clusters = [];
    for (const lx of lefts) {
      if (!clusters.length || Math.abs(lx - clusters[clusters.length - 1].mean) > colTol) {
        clusters.push({ vals: [lx], mean: lx });
      } else {
        const cl = clusters[clusters.length - 1];
        cl.vals.push(lx);
        cl.mean = mean(cl.vals);
      }
    }

    const anchors = clusters.map((c) => c.mean).slice(0, 12);
    const numCols = Math.max(1, anchors.length);
    const table = rawCellsPerRow.map((rc) => {
      const rowOut = Array(numCols).fill('');
      for (const cell of rc) {
        let best = 0;
        let bestDist = Infinity;
        for (let i = 0; i < numCols; i++) {
          const d = Math.abs(cell.left - anchors[i]);
          if (d < bestDist) { bestDist = d; best = i; }
        }
        rowOut[best] = rowOut[best] ? `${rowOut[best]} ${cell.text}` : cell.text;
      }
      return rowOut;
    });

    return { table, numCols };
  }

  function detectDocType(text) {
    const low = String(text || '').toLowerCase();
    if (/\bpurchase\s+order\b|\bp\.o\.\s*(?:no|#|number)?/.test(low)) return 'PO';
    if (/\bpurchase\s+request\b|\bp\.r\.\s*(?:no|#|number)?/.test(low)) return 'PR';
    if (/\baccomplishment\s+report\b|\bactivity\s+report\b|\backnowledg(?:e)?ment\s+receipt\b/.test(low)) return 'AR';
    if (/\bofficial\s+receipt\b|\binvoice\b|\bsubtotal\b|\bvat\b|\btotal\s+due\b/.test(low)) return 'Receipt / Invoice';
    if (/\bmemorandum\b|\bdear\s+|\bsincerely\b|\brespectfully\b|\bsubject\s*:/.test(low)) return 'Memo / Letter';
    if (/\bprogress\s+report\b|\binspection\s+report\b|\bquarterly\s+report\b/.test(low)) return 'Report';
    return 'General Document';
  }

  function detectBestFormat(words, rows, table, numCols, paragraphs, fullText) {
    if (!words.length) {
      return { format: 'pdf', reason: 'No clear text detected. Save as a PDF scan or try a sharper photo.' };
    }
    const isBulletOnly = (s) => /^(?:•|●|▪|◦|■|►|@|e@|©|®|-|\*|·|\d+[.)])$/.test(String(s || '').trim());
    const totalRows = rows.length;
    const bulletLines = (String(fullText || '').match(/^\s*•\s+/gm) || []).length;
    const multiColRows = table.filter((r) => r.filter((c) => {
      const t = String(c || '').trim();
      return t && !isBulletOnly(t);
    }).length >= 2).length;
    const numericTokens = words.filter((w) => /\d/.test(w.text)).length;
    const currencyHits = (fullText.match(/(?:₱|PHP|USD|\$|€|£|\d{1,3}(?:,\d{3})+\.\d{2}|\d+\.\d{2})/gi) || []).length;
    const avgWordsPerLine = totalRows ? words.length / totalRows : 0;
    const longParas = paragraphs.filter((p) => p.split(/\s+/).length >= 14).length;

    const multiRatio = totalRows ? multiColRows / totalRows : 0;
    const numRatio = words.length ? numericTokens / words.length : 0;

    // Bulleted reports (like Accomplishment Reports / memos) are Word documents, NOT spreadsheets
    if (bulletLines >= 2 && currencyHits < 2) {
      return {
        format: 'word',
        reason: `Detected formatted report with ${bulletLines} bullet items. Best exported as Word (.doc) or PDF.`
      };
    }

    if (
      (multiColRows >= 3 && numCols >= 2 && multiRatio >= 0.45 && bulletLines === 0) ||
      (multiColRows >= 2 && numCols >= 3 && (numRatio >= 0.16 || currencyHits >= 2)) ||
      (currencyHits >= 4 && multiColRows >= 2)
    ) {
      return {
        format: 'excel',
        reason: `Detected table layout (${multiColRows} rows across ${numCols} columns${currencyHits ? `, ${currencyHits} amounts` : ''}). Best exported to Excel or CSV.`
      };
    }

    if (longParas >= 1 || (avgWordsPerLine >= 6.0 && numRatio < 0.22 && multiRatio < 0.40)) {
      return {
        format: 'word',
        reason: `Detected text layout (${paragraphs.length} paragraph(s), ${words.length} words). Best exported to Word (.doc).`
      };
    }

    return {
      format: 'pdf',
      reason: `Detected form or mixed layout (${totalRows} lines, ${numCols} col(s)). Best exported to PDF.`
    };
  }

  function preprocessImageForOCR(imageSrc) {
    return new Promise((resolve) => {
      const img = new Image();
      img.onload = () => {
        try {
          const maxDim = 2200;
          let w = img.naturalWidth || img.width;
          let h = img.naturalHeight || img.height;
          if (w > maxDim || h > maxDim) {
            const r = Math.min(maxDim / w, maxDim / h);
            w = Math.max(1, Math.round(w * r));
            h = Math.max(1, Math.round(h * r));
          }
          // Upscale small images slightly for sharper glyphs
          if (w < 1200 && h < 1600) {
            const up = Math.min(1.8, 1400 / Math.max(w, 1));
            w = Math.round(w * up);
            h = Math.round(h * up);
          }

          const canvas = document.createElement('canvas');
          canvas.width = w;
          canvas.height = h;
          const ctx = canvas.getContext('2d');
          ctx.fillStyle = '#ffffff';
          ctx.fillRect(0, 0, w, h);
          ctx.drawImage(img, 0, 0, w, h);

          const imgData = ctx.getImageData(0, 0, w, h);
          const d = imgData.data;

          // Compute luminance histogram to find adaptive paper white point
          const hist = new Uint32Array(256);
          for (let i = 0; i < d.length; i += 4) {
            const lum = Math.round(0.299 * d[i] + 0.587 * d[i + 1] + 0.114 * d[i + 2]);
            hist[lum]++;
          }
          const total = w * h;
          let sum = 0;
          let whitePoint = 225;
          for (let v = 255; v >= 0; v--) {
            sum += hist[v];
            if (sum >= total * 0.18) {
              whitePoint = Math.max(150, v);
              break;
            }
          }
          const blackPoint = Math.max(0, Math.min(90, whitePoint - 125));
          const span = Math.max(40, whitePoint - blackPoint);

          for (let i = 0; i < d.length; i += 4) {
            const lum = 0.299 * d[i] + 0.587 * d[i + 1] + 0.114 * d[i + 2];
            let norm = (lum - blackPoint) / span;
            norm = Math.max(0, Math.min(1, norm));
            // Gentle S-curve / contrast stretch keeps faint ink crisp while whitening folded paper
            norm = norm > 0.78 ? 1 : (norm < 0.30 ? 0 : (norm - 0.30) / 0.48);
            const g = Math.round(norm * 255);
            d[i] = g;
            d[i + 1] = g;
            d[i + 2] = g;
          }
          ctx.putImageData(imgData, 0, 0);
          resolve(canvas.toDataURL('image/png'));
        } catch (_) {
          resolve(imageSrc);
        }
      };
      img.onerror = () => resolve(imageSrc);
      img.src = imageSrc;
    });
  }

  function cleanOcrText(raw) {
    let t = String(raw || '').replace(/\r\n?/g, '\n');

    // Split glued heading + bullet glyph (e.g. "OCTOBER 2026@ Monitored")
    t = t.replace(/([0-9A-Z])(?:\s*)(?:e@|@|©|®|●|•|▪|◦)\s+([A-Z])/g, '$1\n\n• $2');

    const lines = t.split('\n').map((ln) => {
      let s = ln.trim();
      if (!s) return '';
      // Convert common OCR misreads of round bullet dots at start of line
      s = s.replace(/^(?:e@|@|©|®|●|▪|◦|■|►|\*|·|—\s+|-\s+)\s*/, '• ');
      s = s.replace(/^([a-zA-Z]{0,1})@\s+/, '• ');
      // Common truncated signature labels
      s = s.replace(/\bproved\s+By\b/gi, 'Approved By');
      s = s.replace(/\bApproved\s+by\b/g, 'Approved By');
      // Drop pure scribble noise lines like "i i" or "l |"
      if (/^[ilIL|.,:;'"`~_\-^]{1,5}(\s+[ilIL|.,:;'"`~_\-^]{1,3})*$/.test(s)) return '';
      return s;
    });

    return lines.join('\n').replace(/\n{3,}/g, '\n\n').trim();
  }

  function cropLogoInRegion(ctx, fullW, fullH, rx, ry, rw, rh) {
    if (rw < 32 || rh < 32) return null;
    const x0 = Math.max(0, Math.floor(rx));
    const y0 = Math.max(0, Math.floor(ry));
    const w = Math.min(fullW - x0, Math.floor(rw));
    const h = Math.min(fullH - y0, Math.floor(rh));
    if (w < 32 || h < 32) return null;

    const imgData = ctx.getImageData(x0, y0, w, h);
    const d = imgData.data;

    // Estimate background paper color from corners of the region
    let bgR = 235, bgG = 235, bgB = 235, bgCount = 0;
    const samplePt = (px, py) => {
      const i = (py * w + px) * 4;
      bgR += d[i]; bgG += d[i + 1]; bgB += d[i + 2]; bgCount++;
    };
    const padS = Math.min(6, Math.floor(Math.min(w, h) / 4));
    for (let dy = 0; dy < padS; dy++) {
      for (let dx = 0; dx < padS; dx++) {
        samplePt(dx, dy);
        samplePt(w - 1 - dx, dy);
        samplePt(dx, h - 1 - dy);
        samplePt(w - 1 - dx, h - 1 - dy);
      }
    }
    bgR /= (bgCount + 1); bgG /= (bgCount + 1); bgB /= (bgCount + 1);

    // Find tight bounding box of non-background pixels (logo ink/colors)
    let minX = w, minY = h, maxX = 0, maxY = 0, inkPixels = 0;
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        const i = (y * w + x) * 4;
        const dr = Math.abs(d[i] - bgR);
        const dg = Math.abs(d[i + 1] - bgG);
        const db = Math.abs(d[i + 2] - bgB);
        const dist = dr + dg + db;
        // Also detect saturation difference (colored seals!)
        const sat = Math.max(d[i], d[i + 1], d[i + 2]) - Math.min(d[i], d[i + 1], d[i + 2]);
        if (dist > 68 || sat > 38) {
          inkPixels++;
          if (x < minX) minX = x;
          if (y < minY) minY = y;
          if (x > maxX) maxX = x;
          if (y > maxY) maxY = y;
        }
      }
    }

    const totalArea = w * h;
    // Must have real logo content (not empty paper, not tiny speck)
    if (inkPixels < Math.max(120, totalArea * 0.025)) return null;
    const bw = maxX - minX + 1;
    const bh = maxY - minY + 1;
    if (bw < 28 || bh < 28) return null;
    // Avoid grabbing weird thin border lines
    const aspect = bw / bh;
    if (aspect < 0.45 || aspect > 2.2) return null;

    const pad = 6;
    const cx = Math.max(0, x0 + minX - pad);
    const cy = Math.max(0, y0 + minY - pad);
    const cw = Math.min(fullW - cx, bw + pad * 2);
    const ch = Math.min(fullH - cy, bh + pad * 2);

    const outCanvas = document.createElement('canvas');
    outCanvas.width = cw;
    outCanvas.height = ch;
    const octx = outCanvas.getContext('2d');
    octx.drawImage(ctx.canvas, cx, cy, cw, ch, 0, 0, cw, ch);
    return outCanvas.toDataURL('image/png');
  }

  function extractLetterheadLogos(imageSrc, rows, ocrWidth, ocrHeight) {
    return new Promise((resolve) => {
      if (!rows || !rows.length || !ocrWidth || !ocrHeight) {
        resolve({ left: null, right: null });
        return;
      }
      const img = new Image();
      img.onload = () => {
        try {
          const fw = img.naturalWidth || img.width;
          const fh = img.naturalHeight || img.height;
          const scaleX = fw / ocrWidth;
          const scaleY = fh / ocrHeight;

          // Focus on top 22% of document where letterhead seals live
          const topRows = rows.filter((r) => {
            const ry = r.cy * scaleY;
            return ry < fh * 0.23;
          }).slice(0, 6);

          if (!topRows.length) {
            resolve({ left: null, right: null });
            return;
          }

          // Compute central letterhead text horizontal span
          let minTextX = fw;
          let maxTextX = 0;
          let maxTextY = 0;
          for (const r of topRows) {
            for (const w of r.words) {
              // Skip words already far in the outer margins (likely seal text misread by OCR)
              const wl = w.left * scaleX;
              const wr = (w.left + w.width) * scaleX;
              const wb = (w.top + w.height) * scaleY;
              if (wl > fw * 0.20 && wr < fw * 0.80) {
                if (wl < minTextX) minTextX = wl;
                if (wr > maxTextX) maxTextX = wr;
                if (wb > maxTextY) maxTextY = wb;
              }
            }
          }

          // Fallback bounds if letterhead lines were slightly wider
          if (minTextX >= maxTextX) {
            minTextX = fw * 0.27;
            maxTextX = fw * 0.73;
            maxTextY = fh * 0.18;
          }

          const canvas = document.createElement('canvas');
          canvas.width = fw;
          canvas.height = fh;
          const ctx = canvas.getContext('2d');
          ctx.drawImage(img, 0, 0, fw, fh);

          const bandBottom = Math.min(fh * 0.26, Math.max(fh * 0.15, maxTextY + 18));
          const leftMarginW = Math.min(fw * 0.28, Math.max(0, minTextX - 10));
          const rightStartX = Math.max(fw * 0.72, Math.min(fw, maxTextX + 10));
          const rightMarginW = Math.max(0, fw - rightStartX);

          const left = cropLogoInRegion(ctx, fw, fh, fw * 0.02, fh * 0.01, leftMarginW - fw * 0.02, bandBottom);
          const right = cropLogoInRegion(ctx, fw, fh, rightStartX, fh * 0.01, rightMarginW - fw * 0.02, bandBottom);

          resolve({ left, right });
        } catch (_) {
          resolve({ left: null, right: null });
        }
      };
      img.onerror = () => resolve({ left: null, right: null });
      img.src = imageSrc;
    });
  }

  async function scanImage(imageSrc, { psm = 3, onProgress } = {}) {
    if (typeof onProgress === 'function') onProgress('Enhancing image clarity...', 12);
    const enhancedObj = await new Promise((resolve) => {
      preprocessImageForOCR(imageSrc).then((url) => {
        const im = new Image();
        im.onload = () => resolve({ url, w: im.naturalWidth || 1, h: im.naturalHeight || 1 });
        im.onerror = () => resolve({ url, w: 1, h: 1 });
        im.src = url;
      });
    });

    const worker = await ensureWorker(onProgress);
    if (window.Tesseract && window.Tesseract.PSM) {
      try {
        await worker.setParameters({
          tessedit_pageseg_mode: String(psm),
          preserve_interword_spaces: '1'
        });
      } catch (_) {}
    }

    const result = await worker.recognize(enhancedObj.url, {}, { text: true, blocks: true, tsv: true });
    const data = (result && result.data) || {};
    const words = extractWordsFromData(data);
    const { rows, medH } = groupVisualRows(words);
    const { table, numCols } = buildTableFromRows(rows, medH);

    // Automatically crop left/right letterhead logos from the original full-color photo
    const logos = await extractLetterheadLogos(imageSrc, rows, enhancedObj.w, enhancedObj.h);

    // Build clean line-by-line text from OCR output and normalize bullet artifacts
    const rawText = cleanOcrText(data.text || rows.map((r) => r.words.map((w) => w.text).join(' ')).join('\n'));
    const paragraphs = rawText
      ? rawText.split(/\n{2,}/).map((p) => p.replace(/\n/g, ' ').replace(/\s+/g, ' ').trim()).filter(Boolean)
      : [];

    const avgConf = words.length ? Math.round(mean(words.map((w) => w.conf)) * 10) / 10 : Math.round((Number(data.confidence) || 0) * 10) / 10;
    const { format, reason } = detectBestFormat(words, rows, table, numCols, paragraphs, rawText);
    const docType = detectDocType(rawText);

    return {
      ok: true,
      engine: 'tesseract.js',
      text: rawText,
      paragraphs,
      table,
      logos,
      detectedFormat: format,
      detectedDocType: docType,
      reason,
      confidence: avgConf,
      stats: {
        words: words.length,
        lines: rows.length,
        paragraphs: paragraphs.length,
        tableRows: table.length,
        tableCols: numCols
      }
    };
  }

  function isAvailable() {
    return Boolean(window.Tesseract && typeof window.Tesseract.createWorker === 'function');
  }

  window.docuLocalOCR = { scanImage, isAvailable };
})();
