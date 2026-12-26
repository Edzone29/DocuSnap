/* DocuSnap Offline Exporters — Zero external dependencies
 * Supports: PDF (.pdf), Word (.doc), Excel (.xls), CSV (.csv), HTML (.html), JSON Backup
 */

(function () {
  'use strict';

  function escHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function safeFilename(name, ext) {
    const clean = String(name || 'DocuSnap_Report')
      .trim()
      .replace(/[<>:"/\\|?*\x00-\x1f]+/g, '_')
      .replace(/\s+/g, '_')
      .replace(/_+/g, '_')
      .slice(0, 80);
    return `${clean || 'DocuSnap_Report'}.${ext}`;
  }

  function triggerDownload(blob, filename) {
    if (window.DocuSnapAndroid && typeof window.DocuSnapAndroid.saveBase64 === 'function') {
      const reader = new FileReader();
      reader.onload = () => {
        const result = String(reader.result || '');
        const comma = result.indexOf(',');
        const b64 = comma >= 0 ? result.slice(comma + 1) : result;
        window.DocuSnapAndroid.saveBase64(filename, blob.type || 'application/octet-stream', b64);
      };
      reader.readAsDataURL(blob);
      return;
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    a.style.display = 'none';
    document.body.appendChild(a);
    a.click();
    setTimeout(() => {
      document.body.removeChild(a);
      URL.revokeObjectURL(url);
    }, 1500);
  }

  function loadImage(src) {
    return new Promise((resolve, reject) => {
      const img = new Image();
      img.onload = () => resolve(img);
      img.onerror = () => reject(new Error('Failed to load image for export'));
      img.src = src;
    });
  }

  /* Render image onto white background canvas and return baseline JPEG bytes + dimensions */
  async function toJpegBytes(dataUrl, { maxDim = 1600, quality = 0.85 } = {}) {
    const img = await loadImage(dataUrl);
    let w = img.naturalWidth || img.width;
    let h = img.naturalHeight || img.height;
    if (!w || !h) throw new Error('Invalid image dimensions');

    if (w > maxDim || h > maxDim) {
      const ratio = Math.min(maxDim / w, maxDim / h);
      w = Math.max(1, Math.round(w * ratio));
      h = Math.max(1, Math.round(h * ratio));
    }

    const canvas = document.createElement('canvas');
    canvas.width = w;
    canvas.height = h;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = '#ffffff';
    ctx.fillRect(0, 0, w, h);
    ctx.drawImage(img, 0, 0, w, h);

    const jpegDataUrl = canvas.toDataURL('image/jpeg', quality);
    const base64 = jpegDataUrl.split(',')[1];
    const binary = atob(base64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return { bytes, width: w, height: h, dataUrl: jpegDataUrl };
  }

  function pdfSanitize(str) {
    return String(str ?? '')
      .replace(/\r\n|\r|\n/g, ' ')
      .replace(/[^\x20-\x7E]/g, (ch) => {
        const map = {
          '–': '-', '—': '-', '‘': "'", '’': "'", '“': '"', '”': '"',
          '•': '-', '…': '...', '₱': 'PHP ', '€': 'EUR ', '£': 'GBP ',
          '¥': 'JPY ', '×': 'x', '°': ' deg', '\u00a0': ' '
        };
        return map[ch] || '';
      });
  }

  function pdfEscape(str) {
    return pdfSanitize(str)
      .replace(/\\/g, '\\\\')
      .replace(/\(/g, '\\(')
      .replace(/\)/g, '\\)');
  }

  /* Approximate Helvetica text width in points for wrapping */
  function approxTextWidth(text, fontSize, bold = false) {
    const factor = bold ? 0.54 : 0.49;
    return pdfSanitize(text).length * fontSize * factor;
  }

  function wrapPdfText(text, maxWidth, fontSize, bold = false, maxLines = 3) {
    const cleaned = pdfSanitize(text).trim();
    if (!cleaned) return [];
    const words = cleaned.split(/\s+/);
    const lines = [];
    let current = '';

    for (const word of words) {
      const candidate = current ? `${current} ${word}` : word;
      if (approxTextWidth(candidate, fontSize, bold) <= maxWidth) {
        current = candidate;
      } else {
        if (current) lines.push(current);
        current = word;
        if (lines.length === maxLines - 1) break;
      }
    }
    if (current) {
      while (approxTextWidth(current, fontSize, bold) > maxWidth && current.length > 3) {
        current = current.slice(0, -1);
      }
      lines.push(current);
    }
    return lines.slice(0, maxLines);
  }

  function getGridDims(perPage, orientation) {
    const landscape = orientation === 'landscape';
    switch (Number(perPage)) {
      case 1: return { cols: 1, rows: 1 };
      case 2: return landscape ? { cols: 2, rows: 1 } : { cols: 1, rows: 2 };
      case 4: return { cols: 2, rows: 2 };
      case 6: return landscape ? { cols: 3, rows: 2 } : { cols: 2, rows: 3 };
      default: return { cols: 1, rows: 2 };
    }
  }

  function buildReportFilename(report, ext) {
    const parts = [report.type, report.refNo, report.title].filter(Boolean);
    return safeFilename(parts.join('_') || 'DocuSnap_Report', ext);
  }

  /* ==========================================================================
   * 1. PURE-JS PDF 1.4 GENERATOR (Zero dependencies, real downloadable .pdf)
   * ========================================================================== */
  async function exportToPDF(report, opts = {}) {
    const photos = report.photos || [];
    if (!photos.length) throw new Error('Add at least one photo before exporting.');

    const paperSize = (opts.paperSize || 'a4').toLowerCase();
    const orientation = (opts.orientation || 'portrait').toLowerCase();
    const perPage = Number(opts.layoutPerPage) || 2;
    const showHeaders = opts.showHeaders !== false;
    const showSignatures = opts.showSignatures !== false;
    const showPageNumbers = opts.showPageNumbers !== false;
    const orgName = opts.orgName || '';
    const orgSubtitle = opts.orgSubtitle || '';

    // Page dimensions in PDF points (72 pt = 1 inch)
    let pageW = paperSize === 'letter' ? 612 : 595.28;
    let pageH = paperSize === 'letter' ? 792 : 841.89;
    if (orientation === 'landscape') [pageW, pageH] = [pageH, pageW];

    const margin = 34;
    const { cols, rows } = getGridDims(perPage, orientation);
    const totalPages = Math.ceil(photos.length / perPage);

    // Prepare JPEG buffers for all photos
    const preparedPhotos = [];
    for (const p of photos) {
      const jpg = await toJpegBytes(p.dataUrl, {
        maxDim: opts.maxImageDim || 1600,
        quality: opts.imageQuality || 0.85
      });
      preparedPhotos.push({ ...p, jpg });
    }

    // Optional logo image
    let logoJpg = null;
    if (showHeaders && opts.logoDataUrl) {
      try {
        logoJpg = await toJpegBytes(opts.logoDataUrl, { maxDim: 400, quality: 0.9 });
      } catch (_) {
        logoJpg = null;
      }
    }

    // PDF object writer with exact byte offsets
    const enc = new TextEncoder();
    const chunks = [];
    let byteOffset = 0;
    const objOffsets = [0]; // index 0 unused

    function pushBytes(arr) {
      chunks.push(arr);
      byteOffset += arr.byteLength;
    }

    function pushStr(str) {
      pushBytes(enc.encode(str));
    }

    const objects = []; // reserved IDs start at 1
    function reserveObj() {
      objects.push(null);
      return objects.length;
    }

    function writeObj(id, bodyParts) {
      objOffsets[id] = byteOffset;
      pushStr(`${id} 0 obj\n`);
      for (const part of bodyParts) {
        if (typeof part === 'string') pushStr(part);
        else pushBytes(part);
      }
      pushStr('\nendobj\n');
    }

    pushStr('%PDF-1.4\n%\xFF\xFF\xFF\xFF\n');

    const catalogId = reserveObj();
    const pagesId = reserveObj();
    const fontRegularId = reserveObj();
    const fontBoldId = reserveObj();

    // Reserve image XObjects
    let logoObjId = null;
    if (logoJpg) logoObjId = reserveObj();
    const photoObjIds = preparedPhotos.map(() => reserveObj());

    const pageIds = [];
    const contentIds = [];
    for (let i = 0; i < totalPages; i++) {
      pageIds.push(reserveObj());
      contentIds.push(reserveObj());
    }

    // Build page content streams
    const pageStreams = [];
    for (let pageIdx = 0; pageIdx < totalPages; pageIdx++) {
      const cmds = [];
      const contentW = pageW - margin * 2;
      let topY = pageH - margin;

      const drawText = (text, x, y, size, bold = false, rgb = [0.08, 0.11, 0.16]) => {
        if (!text) return;
        const font = bold ? '/F2' : '/F1';
        cmds.push(
          `BT ${font} ${size.toFixed(2)} Tf ` +
          `${rgb[0].toFixed(3)} ${rgb[1].toFixed(3)} ${rgb[2].toFixed(3)} rg ` +
          `${x.toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(text)}) Tj ET`
        );
      };

      const drawRectStroke = (x, y, w, h, rgb = [0.80, 0.84, 0.88], lw = 0.75) => {
        cmds.push(
          `q ${lw} w ${rgb[0].toFixed(3)} ${rgb[1].toFixed(3)} ${rgb[2].toFixed(3)} RG ` +
          `${x.toFixed(2)} ${y.toFixed(2)} ${w.toFixed(2)} ${h.toFixed(2)} re S Q`
        );
      };

      const drawRectFill = (x, y, w, h, rgb = [0.95, 0.97, 0.99]) => {
        cmds.push(
          `q ${rgb[0].toFixed(3)} ${rgb[1].toFixed(3)} ${rgb[2].toFixed(3)} rg ` +
          `${x.toFixed(2)} ${y.toFixed(2)} ${w.toFixed(2)} ${h.toFixed(2)} re f Q`
        );
      };

      const drawLine = (x1, y1, x2, y2, rgb = [0.75, 0.79, 0.84], lw = 0.75) => {
        cmds.push(
          `q ${lw} w ${rgb[0].toFixed(3)} ${rgb[1].toFixed(3)} ${rgb[2].toFixed(3)} RG ` +
          `${x1.toFixed(2)} ${y1.toFixed(2)} m ${x2.toFixed(2)} ${y2.toFixed(2)} l S Q`
        );
      };

      // Header on page 1 (compact running header on subsequent pages)
      if (showHeaders) {
        if (pageIdx === 0) {
          let headerTextX = margin;
          let logoBottom = topY;
          if (logoJpg && logoObjId) {
            const maxLogoH = 40;
            const maxLogoW = 70;
            const scale = Math.min(maxLogoW / logoJpg.width, maxLogoH / logoJpg.height);
            const lw = logoJpg.width * scale;
            const lh = logoJpg.height * scale;
            const ly = topY - lh;
            cmds.push(`q ${lw.toFixed(2)} 0 0 ${lh.toFixed(2)} ${margin.toFixed(2)} ${ly.toFixed(2)} cm /Logo Do Q`);
            headerTextX = margin + lw + 10;
            logoBottom = ly;
          }

          if (orgName) {
            drawText(orgName, headerTextX, topY - 12, 12.5, true, [0.06, 0.14, 0.30]);
            if (orgSubtitle) {
              drawText(orgSubtitle, headerTextX, topY - 24, 8.5, false, [0.35, 0.42, 0.50]);
            }
          } else {
            drawText(report.title || 'Photo Documentation Report', headerTextX, topY - 14, 13, true, [0.06, 0.14, 0.30]);
            if (orgSubtitle) {
              drawText(orgSubtitle, headerTextX, topY - 26, 8.5, false, [0.35, 0.42, 0.50]);
            }
          }

          // Doc type badge top-right
          const badgeText = pdfSanitize(report.type || 'REPORT').toUpperCase();
          const badgeW = Math.max(54, approxTextWidth(badgeText, 8.5, true) + 18);
          const badgeH = 19;
          const badgeX = pageW - margin - badgeW;
          const badgeY = topY - 19;
          drawRectFill(badgeX, badgeY, badgeW, badgeH, [0.145, 0.388, 0.922]);
          const btx = badgeX + (badgeW - approxTextWidth(badgeText, 8.5, true)) / 2;
          drawText(badgeText, btx, badgeY + 6.5, 8.5, true, [1, 1, 1]);

          topY = Math.min(topY - 34, logoBottom - 6);
          drawLine(margin, topY, pageW - margin, topY, [0.145, 0.388, 0.922], 1.3);
          topY -= 10;

          // Metadata summary strip
          const metaPairs = [];
          if (report.title && orgName) metaPairs.push(['Title', report.title]);
          if (report.refNo) metaPairs.push(['Ref / Control No.', report.refNo]);
          if (report.date) metaPairs.push(['Date', report.date]);
          if (report.office) metaPairs.push(['Office / Dept', report.office]);
          if (report.location) metaPairs.push(['Location', report.location]);
          if (report.amount) metaPairs.push(['Amount', report.amount]);

          if (metaPairs.length) {
            const metaCols = metaPairs.length > 2 ? 3 : metaPairs.length;
            const metaRows = Math.ceil(metaPairs.length / metaCols);
            const rowH = 15;
            const boxH = metaRows * rowH + 10;
            drawRectFill(margin, topY - boxH, contentW, boxH, [0.955, 0.968, 0.988]);
            drawRectStroke(margin, topY - boxH, contentW, boxH, [0.85, 0.89, 0.94], 0.6);

            const colW = contentW / metaCols;
            metaPairs.forEach(([label, val], idx) => {
              const r = Math.floor(idx / metaCols);
              const c = idx % metaCols;
              const mx = margin + c * colW + 7;
              const my = topY - 14 - r * rowH;
              const maxValW = colW - 14;
              const combined = `${label}: ${val}`;
              const trimmed = wrapPdfText(combined, maxValW, 7.8, false, 1)[0] || combined;
              drawText(trimmed, mx, my, 7.8, false, [0.15, 0.22, 0.31]);
            });
            topY -= boxH + 10;
          } else {
            topY -= 4;
          }
        } else {
          // Compact running header
          const left = [report.type, report.refNo, report.title].filter(Boolean).join(' — ');
          drawText(wrapPdfText(left, contentW - 80, 8.5, true, 1)[0] || left, margin, topY - 10, 8.5, true, [0.22, 0.29, 0.38]);
          if (report.date) {
            const dw = approxTextWidth(report.date, 8, false);
            drawText(report.date, pageW - margin - dw, topY - 10, 8, false, [0.45, 0.52, 0.60]);
          }
          topY -= 16;
          drawLine(margin, topY, pageW - margin, topY, [0.80, 0.84, 0.88], 0.7);
          topY -= 10;
        }
      }

      // Reserve bottom space for signatures (last page) and footer
      const footerH = showPageNumbers ? 18 : 6;
      const isLastPage = pageIdx === totalPages - 1;
      const hasSigData = showSignatures && isLastPage && (
        opts.preparedBy || opts.reviewedBy || opts.approvedBy || showSignatures
      );
      const sigBlockH = hasSigData ? 62 : 0;
      const bottomY = margin + footerH + sigBlockH;

      // Photo grid area
      const gridH = Math.max(120, topY - bottomY);
      const gap = 10;
      const cellW = (contentW - gap * (cols - 1)) / cols;
      const cellH = (gridH - gap * (rows - 1)) / rows;
      const captionBoxH = perPage === 6 ? 34 : 42;

      const sliceStart = pageIdx * perPage;
      const slice = preparedPhotos.slice(sliceStart, sliceStart + perPage);

      slice.forEach((item, localIdx) => {
        const r = Math.floor(localIdx / cols);
        const c = localIdx % cols;
        const cx = margin + c * (cellW + gap);
        const cy = topY - (r + 1) * cellH - r * gap;

        // Card border
        drawRectFill(cx, cy, cellW, cellH, [1, 1, 1]);
        drawRectStroke(cx, cy, cellW, cellH, [0.78, 0.82, 0.87], 0.75);

        // Caption background strip
        drawRectFill(cx + 0.5, cy + 0.5, cellW - 1, captionBoxH, [0.972, 0.980, 0.990]);
        drawLine(cx, cy + captionBoxH, cx + cellW, cy + captionBoxH, [0.84, 0.87, 0.91], 0.5);

        // Image area (aspect-fit centered)
        const pad = 6;
        const imgBoxX = cx + pad;
        const imgBoxY = cy + captionBoxH + pad;
        const imgBoxW = cellW - pad * 2;
        const imgBoxH = Math.max(20, cellH - captionBoxH - pad * 2);

        const scale = Math.min(imgBoxW / item.jpg.width, imgBoxH / item.jpg.height);
        const dw = item.jpg.width * scale;
        const dh = item.jpg.height * scale;
        const dx = imgBoxX + (imgBoxW - dw) / 2;
        const dy = imgBoxY + (imgBoxH - dh) / 2;

        const globalIdx = sliceStart + localIdx;
        cmds.push(`q ${dw.toFixed(2)} 0 0 ${dh.toFixed(2)} ${dx.toFixed(2)} ${dy.toFixed(2)} cm /Im${globalIdx} Do Q`);

        // Index badge overlay in top-left of card
        const numLabel = `#${globalIdx + 1}`;
        const nw = approxTextWidth(numLabel, 7.5, true) + 9;
        drawRectFill(cx + 6, cy + cellH - 19, nw, 13, [0.06, 0.14, 0.30]);
        drawText(numLabel, cx + 10.5, cy + cellH - 10, 7.5, true, [1, 1, 1]);

        // Caption text
        const textMaxW = cellW - 12;
        const capTitle = item.caption || item.name || `Photo ${globalIdx + 1}`;
        const capLines = wrapPdfText(capTitle, textMaxW, perPage === 6 ? 7.3 : 8.2, true, perPage === 6 ? 1 : 2);
        let ty = cy + captionBoxH - 12;
        for (const line of capLines) {
          drawText(line, cx + 6, ty, perPage === 6 ? 7.3 : 8.2, true, [0.09, 0.13, 0.19]);
          ty -= 9.5;
        }
        const metaSub = [item.date, item.remarks].filter(Boolean).join('  |  ');
        if (metaSub) {
          const subLine = wrapPdfText(metaSub, textMaxW, 6.8, false, 1)[0];
          if (subLine) {
            drawText(subLine, cx + 6, cy + 7, 6.8, false, [0.38, 0.45, 0.54]);
          }
        }
      });

      // Signature block on last page
      if (hasSigData) {
        const sigs = [
          { role: opts.preparedRole || 'Prepared by', name: opts.preparedBy || '' },
          { role: opts.reviewedRole || 'Reviewed by', name: opts.reviewedBy || '' },
          { role: opts.approvedRole || 'Approved by', name: opts.approvedBy || '' }
        ];
        const sigAreaY = margin + footerH + 6;
        const sigColW = contentW / 3;
        sigs.forEach((s, i) => {
          const sx = margin + i * sigColW + 10;
          const lineW = sigColW - 24;
          drawText(s.role + ':', sx, sigAreaY + 42, 7.8, false, [0.38, 0.45, 0.54]);
          drawLine(sx, sigAreaY + 18, sx + lineW, sigAreaY + 18, [0.25, 0.30, 0.38], 0.7);
          if (s.name) {
            drawText(wrapPdfText(s.name, lineW, 8.2, true, 1)[0] || s.name, sx, sigAreaY + 7, 8.2, true, [0.08, 0.11, 0.16]);
          }
        });
      }

      // Subtle diagonal watermark (e.g. "edzone")
      const wmText = opts.showWatermark === false ? '' : pdfSanitize(opts.watermarkText || 'edzone').trim();
      if (wmText) {
        const wmSize = 54;
        const wmW = approxTextWidth(wmText, wmSize, true);
        const rad = 0.61; // ~35 deg
        const cos = Math.cos(rad);
        const sin = Math.sin(rad);
        const cx = pageW / 2;
        const cy = pageH / 2;
        const tx = cx - (wmW / 2) * cos + (wmSize * 0.3) * sin;
        const ty = cy - (wmW / 2) * sin - (wmSize * 0.3) * cos;
        cmds.push(
          `q BT /F2 ${wmSize} Tf 0.87 0.89 0.92 rg ` +
          `${cos.toFixed(4)} ${sin.toFixed(4)} ${(-sin).toFixed(4)} ${cos.toFixed(4)} ${tx.toFixed(2)} ${ty.toFixed(2)} Tm ` +
          `(${pdfEscape(wmText)}) Tj ET Q`
        );
      }

      // Footer
      if (showPageNumbers) {
        const wmSuffix = wmText ? `  |  ${wmText}` : '';
        const footerLeft = pdfSanitize(`Generated offline with DocuSnap${wmSuffix}  |  ${report.type || 'Report'}${report.refNo ? ' - ' + report.refNo : ''}`);
        drawText(footerLeft, margin, margin + 2, 7.2, false, [0.48, 0.54, 0.62]);
        const pgText = `Page ${pageIdx + 1} of ${totalPages}`;
        const pgW = approxTextWidth(pgText, 7.2, false);
        drawText(pgText, pageW - margin - pgW, margin + 2, 7.2, false, [0.48, 0.54, 0.62]);
      }

      pageStreams.push(cmds.join('\n'));
    }

    // Write catalog, pages, fonts
    writeObj(catalogId, [`<< /Type /Catalog /Pages ${pagesId} 0 R >>`]);
    writeObj(pagesId, [`<< /Type /Pages /Kids [${pageIds.map((id) => `${id} 0 R`).join(' ')}] /Count ${totalPages} >>`]);
    writeObj(fontRegularId, [`<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>`]);
    writeObj(fontBoldId, [`<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>`]);

    // Write logo XObject
    if (logoJpg && logoObjId) {
      writeObj(logoObjId, [
        `<< /Type /XObject /Subtype /Image /Width ${logoJpg.width} /Height ${logoJpg.height} ` +
        `/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${logoJpg.bytes.length} >>\nstream\n`,
        logoJpg.bytes,
        '\nendstream'
      ]);
    }

    // Write photo XObjects
    preparedPhotos.forEach((p, idx) => {
      writeObj(photoObjIds[idx], [
        `<< /Type /XObject /Subtype /Image /Width ${p.jpg.width} /Height ${p.jpg.height} ` +
        `/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${p.jpg.bytes.length} >>\nstream\n`,
        p.jpg.bytes,
        '\nendstream'
      ]);
    });

    // Write page objects and content streams
    for (let i = 0; i < totalPages; i++) {
      const xobjEntries = [];
      if (logoJpg && logoObjId) xobjEntries.push(`/Logo ${logoObjId} 0 R`);
      const sliceStart = i * perPage;
      const sliceEnd = Math.min(preparedPhotos.length, sliceStart + perPage);
      for (let j = sliceStart; j < sliceEnd; j++) {
        xobjEntries.push(`/Im${j} ${photoObjIds[j]} 0 R`);
      }

      const streamBytes = enc.encode(pageStreams[i]);
      writeObj(contentIds[i], [
        `<< /Length ${streamBytes.length} >>\nstream\n`,
        streamBytes,
        '\nendstream'
      ]);

      writeObj(pageIds[i], [
        `<< /Type /Page /Parent ${pagesId} 0 R /MediaBox [0 0 ${pageW.toFixed(2)} ${pageH.toFixed(2)}] ` +
        `/Resources << /Font << /F1 ${fontRegularId} 0 R /F2 ${fontBoldId} 0 R >> ` +
        `/XObject << ${xobjEntries.join(' ')} >> >> ` +
        `/Contents ${contentIds[i]} 0 R >>`
      ]);
    }

    // Write XRef table
    const xrefOffset = byteOffset;
    pushStr(`xref\n0 ${objects.length + 1}\n`);
    pushStr('0000000000 65535 f \n');
    for (let id = 1; id <= objects.length; id++) {
      const off = String(objOffsets[id]).padStart(10, '0');
      pushStr(`${off} 00000 n \n`);
    }

    pushStr(
      `trailer\n<< /Size ${objects.length + 1} /Root ${catalogId} 0 R >>\n` +
      `startxref\n${xrefOffset}\n%%EOF`
    );

    const blob = new Blob(chunks, { type: 'application/pdf' });
    const filename = buildReportFilename(report, 'pdf');
    triggerDownload(blob, filename);
    return filename;
  }

  /* ==========================================================================
   * 2. WORD (.doc) & STANDALONE HTML (.html) BUILDER
   * ========================================================================== */
  function buildDocumentHTML(report, opts = {}, forWord = false) {
    const photos = report.photos || [];
    const perPage = Number(opts.layoutPerPage) || 2;
    const orientation = opts.orientation === 'landscape' ? 'landscape' : 'portrait';
    const { cols } = getGridDims(perPage, orientation);
    const colWidthPct = (100 / cols).toFixed(2);
    const showHeaders = opts.showHeaders !== false;
    const showSignatures = opts.showSignatures !== false;
    const orgName = opts.orgName || '';
    const orgSubtitle = opts.orgSubtitle || '';
    const pageSizeCss = opts.paperSize === 'letter' ? 'letter' : 'A4';

    const metaItems = [
      report.refNo ? ['Ref / Control No.', report.refNo] : null,
      report.date ? ['Date', report.date] : null,
      report.office ? ['Office / Dept', report.office] : null,
      report.location ? ['Location', report.location] : null,
      report.amount ? ['Amount', report.amount] : null,
      report.notes ? ['Notes', report.notes] : null
    ].filter(Boolean);

    const pagesHtml = [];
    for (let start = 0; start < photos.length; start += perPage) {
      const slice = photos.slice(start, start + perPage);
      let rowsHtml = '';
      for (let i = 0; i < slice.length; i += cols) {
        rowsHtml += '<tr>';
        for (let c = 0; c < cols; c++) {
          const item = slice[i + c];
          if (!item) {
            rowsHtml += `<td style="width:${colWidthPct}%;border:none;"></td>`;
            continue;
          }
          const idx = start + i + c + 1;
          const imgMaxH = perPage === 1 ? '620px' : perPage === 2 ? '320px' : perPage === 4 ? '230px' : '165px';
          const metaLine = [item.date, item.remarks].filter(Boolean).join(' • ');
          rowsHtml += `
            <td style="width:${colWidthPct}%;vertical-align:top;padding:8px;border:1px solid #cbd5e1;background:#ffffff;">
              <div style="text-align:center;background:#f8fafc;padding:6px;margin-bottom:6px;">
                <img src="${item.dataUrl}" alt="${escHtml(item.caption || 'Photo ' + idx)}"
                     style="max-width:100%;max-height:${imgMaxH};height:auto;display:block;margin:0 auto;" />
              </div>
              <div style="font-size:12px;font-weight:bold;color:#0f172a;margin-bottom:2px;">
                #${idx} ${escHtml(item.caption || item.name || 'Photo ' + idx)}
              </div>
              ${metaLine ? `<div style="font-size:10.5px;color:#475569;">${escHtml(metaLine)}</div>` : ''}
            </td>`;
        }
        rowsHtml += '</tr>';
      }

      const isLast = start + perPage >= photos.length;
      const pageBreak = !isLast ? 'page-break-after:always;' : '';
      pagesHtml.push(`
        <div class="doc-page" style="${pageBreak}">
          ${showHeaders && start === 0 ? `
            <table style="width:100%;border-collapse:collapse;border-bottom:2px solid #2563eb;margin-bottom:10px;padding-bottom:8px;">
              <tr>
                ${opts.logoDataUrl ? `<td style="width:68px;vertical-align:middle;padding-bottom:6px;"><img src="${opts.logoDataUrl}" style="max-width:60px;max-height:48px;"/></td>` : ''}
                <td style="vertical-align:middle;padding-bottom:6px;">
                  <div style="font-size:17px;font-weight:bold;color:#0f172a;">${escHtml(orgName || report.title || 'Photo Documentation Report')}</div>
                  ${orgName && report.title ? `<div style="font-size:13px;font-weight:bold;color:#1e3a8a;">${escHtml(report.title)}</div>` : ''}
                  ${orgSubtitle ? `<div style="font-size:11px;color:#475569;">${escHtml(orgSubtitle)}</div>` : ''}
                </td>
                <td style="text-align:right;vertical-align:middle;width:130px;padding-bottom:6px;">
                  <span style="display:inline-block;background:#2563eb;color:#ffffff;font-weight:bold;font-size:11px;padding:4px 10px;border-radius:4px;text-transform:uppercase;">${escHtml(report.type || 'REPORT')}</span>
                </td>
              </tr>
            </table>
            ${metaItems.length ? `
              <table style="width:100%;border-collapse:collapse;margin-bottom:12px;background:#f1f5f9;border:1px solid #cbd5e1;font-size:11px;">
                <tr>
                  ${metaItems.slice(0, 3).map(([k, v]) => `<td style="padding:5px 8px;border:1px solid #cbd5e1;"><strong>${escHtml(k)}:</strong> ${escHtml(v)}</td>`).join('')}
                </tr>
                ${metaItems.length > 3 ? `
                <tr>
                  ${metaItems.slice(3, 6).map(([k, v]) => `<td style="padding:5px 8px;border:1px solid #cbd5e1;"><strong>${escHtml(k)}:</strong> ${escHtml(v)}</td>`).join('')}
                </tr>` : ''}
              </table>` : ''}
          ` : showHeaders ? `
            <div style="font-size:11px;color:#334155;border-bottom:1px solid #cbd5e1;padding-bottom:4px;margin-bottom:10px;">
              <strong>${escHtml([report.type, report.refNo, report.title].filter(Boolean).join(' — '))}</strong>
              ${report.date ? `<span style="float:right;color:#64748b;">${escHtml(report.date)}</span>` : ''}
            </div>
          ` : ''}

          <table style="width:100%;border-collapse:separate;border-spacing:8px;table-layout:fixed;">
            ${rowsHtml}
          </table>

          ${isLast && showSignatures ? `
            <table style="width:100%;border-collapse:collapse;margin-top:26px;font-size:11px;color:#334155;">
              <tr>
                <td style="width:33.3%;padding:8px 16px 0 0;vertical-align:bottom;">
                  <div style="color:#64748b;margin-bottom:28px;">${escHtml(opts.preparedRole || 'Prepared by')}:</div>
                  <div style="border-top:1px solid #334155;padding-top:4px;font-weight:bold;color:#0f172a;">${escHtml(opts.preparedBy || ' ')}</div>
                </td>
                <td style="width:33.3%;padding:8px 16px 0 0;vertical-align:bottom;">
                  <div style="color:#64748b;margin-bottom:28px;">${escHtml(opts.reviewedRole || 'Reviewed by')}:</div>
                  <div style="border-top:1px solid #334155;padding-top:4px;font-weight:bold;color:#0f172a;">${escHtml(opts.reviewedBy || ' ')}</div>
                </td>
                <td style="width:33.3%;padding:8px 0 0 0;vertical-align:bottom;">
                  <div style="color:#64748b;margin-bottom:28px;">${escHtml(opts.approvedRole || 'Approved by')}:</div>
                  <div style="border-top:1px solid #334155;padding-top:4px;font-weight:bold;color:#0f172a;">${escHtml(opts.approvedBy || ' ')}</div>
                </td>
              </tr>
            </table>
          ` : ''}
          ${opts.showWatermark === false ? '' : `
            <div style="margin-top:12px;text-align:right;font-size:10px;color:#94a3b8;letter-spacing:0.06em;">
              ${escHtml(opts.watermarkText || 'edzone')} · DocuSnap
            </div>
          `}
        </div>
      `);
    }

    const nsAttrs = forWord
      ? `xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:w="urn:schemas-microsoft-com:office:word" xmlns="http://www.w3.org/TR/REC-html40"`
      : '';

    const wordXml = forWord ? `<!--[if gte mso 9]><xml><w:WordDocument><w:View>Print</w:View><w:Zoom>100</w:Zoom></w:WordDocument></xml><![endif]-->` : '';

    return `<!DOCTYPE html>
<html ${nsAttrs}>
<head>
  <meta charset="utf-8"/>
  <title>${escHtml(report.title || 'DocuSnap Report')}</title>
  ${wordXml}
  <style>
    @page { size: ${pageSizeCss} ${orientation}; margin: 14mm; }
    body { font-family: Arial, Helvetica, sans-serif; color: #0f172a; margin: 0; padding: 16px; background: #ffffff; }
    .doc-page { max-width: 960px; margin: 0 auto 24px auto; }
    @media print { body { padding: 0; } .doc-page { max-width: none; margin: 0; } }
  </style>
</head>
<body>
  ${pagesHtml.join('\n')}
</body>
</html>`;
  }

  async function exportToWord(report, opts = {}) {
    if (!report.photos || !report.photos.length) {
      throw new Error('Add at least one photo before exporting.');
    }
    const html = '\ufeff' + buildDocumentHTML(report, opts, true);
    const blob = new Blob([html], { type: 'application/msword;charset=utf-8' });
    const filename = buildReportFilename(report, 'doc');
    triggerDownload(blob, filename);
    return filename;
  }

  async function exportToHTML(report, opts = {}) {
    if (!report.photos || !report.photos.length) {
      throw new Error('Add at least one photo before exporting.');
    }
    const html = buildDocumentHTML(report, opts, false);
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
    const filename = buildReportFilename(report, 'html');
    triggerDownload(blob, filename);
    return filename;
  }

  /* ==========================================================================
   * 3. EXCEL (.xls) EXPORTER — Works for a single report or multiple reports
   * ========================================================================== */
  function flattenReports(reportsOrReport) {
    const list = Array.isArray(reportsOrReport) ? reportsOrReport : [reportsOrReport];
    const rows = [];
    for (const r of list) {
      const photos = r.photos || [];
      if (!photos.length) {
        rows.push({
          type: r.type || '',
          refNo: r.refNo || '',
          title: r.title || '',
          reportDate: r.date || '',
          office: r.office || '',
          location: r.location || '',
          amount: r.amount || '',
          photoNo: '',
          caption: '',
          photoDate: '',
          remarks: r.notes || '',
          fileName: ''
        });
      } else {
        photos.forEach((p, idx) => {
          rows.push({
            type: r.type || '',
            refNo: r.refNo || '',
            title: r.title || '',
            reportDate: r.date || '',
            office: r.office || '',
            location: r.location || '',
            amount: r.amount || '',
            photoNo: idx + 1,
            caption: p.caption || '',
            photoDate: p.date || '',
            remarks: p.remarks || r.notes || '',
            fileName: p.name || ''
          });
        });
      }
    }
    return rows;
  }

  function exportToExcel(reportsOrReport, baseName = 'DocuSnap_Records') {
    const rows = flattenReports(reportsOrReport);
    if (!rows.length) throw new Error('No records to export.');

    const headers = [
      'Document Type', 'Ref / Control No.', 'Report Title', 'Report Date',
      'Office / Dept', 'Location', 'Amount', 'Photo #',
      'Photo Caption', 'Photo Date', 'Remarks', 'Original File'
    ];

    const bodyRows = rows.map((row) => `
      <tr>
        <td>${escHtml(row.type)}</td>
        <td>${escHtml(row.refNo)}</td>
        <td>${escHtml(row.title)}</td>
        <td>${escHtml(row.reportDate)}</td>
        <td>${escHtml(row.office)}</td>
        <td>${escHtml(row.location)}</td>
        <td>${escHtml(row.amount)}</td>
        <td style="text-align:center;">${escHtml(row.photoNo)}</td>
        <td>${escHtml(row.caption)}</td>
        <td>${escHtml(row.photoDate)}</td>
        <td>${escHtml(row.remarks)}</td>
        <td>${escHtml(row.fileName)}</td>
      </tr>`).join('');

    const html = `\ufeff<html xmlns:o="urn:schemas-microsoft-com:office:office"
      xmlns:x="urn:schemas-microsoft-com:office:excel"
      xmlns="http://www.w3.org/TR/REC-html40">
      <head>
        <meta charset="utf-8"/>
        <style>
          table { border-collapse: collapse; font-family: Arial, sans-serif; font-size: 11pt; }
          th { background: #1e3a8a; color: #ffffff; font-weight: bold; border: 1px solid #94a3b8; padding: 6px 8px; text-align: left; }
          td { border: 1px solid #cbd5e1; padding: 5px 8px; vertical-align: top; }
        </style>
      </head>
      <body>
        <table>
          <thead>
            <tr>${headers.map((h) => `<th>${escHtml(h)}</th>`).join('')}</tr>
          </thead>
          <tbody>${bodyRows}</tbody>
        </table>
      </body>
    </html>`;

    const blob = new Blob([html], { type: 'application/vnd.ms-excel;charset=utf-8' });
    const filename = safeFilename(baseName, 'xls');
    triggerDownload(blob, filename);
    return filename;
  }

  /* ==========================================================================
   * 4. CSV (.csv) EXPORTER
   * ========================================================================== */
  function csvCell(val) {
    const s = String(val ?? '');
    if (/[",\n\r]/.test(s)) return `"${s.replace(/"/g, '""')}"`;
    return s;
  }

  function exportToCSV(reportsOrReport, baseName = 'DocuSnap_Records') {
    const rows = flattenReports(reportsOrReport);
    if (!rows.length) throw new Error('No records to export.');

    const headers = [
      'Document Type', 'Ref / Control No.', 'Report Title', 'Report Date',
      'Office / Dept', 'Location', 'Amount', 'Photo #',
      'Photo Caption', 'Photo Date', 'Remarks', 'Original File'
    ];

    const lines = [headers.map(csvCell).join(',')];
    for (const r of rows) {
      lines.push([
        r.type, r.refNo, r.title, r.reportDate, r.office, r.location,
        r.amount, r.photoNo, r.caption, r.photoDate, r.remarks, r.fileName
      ].map(csvCell).join(','));
    }

    const blob = new Blob(['\ufeff' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
    const filename = safeFilename(baseName, 'csv');
    triggerDownload(blob, filename);
    return filename;
  }

  /* ==========================================================================
   * 5. JSON BACKUP EXPORTER
   * ========================================================================== */
  function exportBackupJSON(backupData) {
    const dateStamp = new Date().toISOString().slice(0, 10);
    const json = JSON.stringify(backupData);
    const blob = new Blob([json], { type: 'application/json;charset=utf-8' });
    const filename = safeFilename(`DocuSnap_Backup_${dateStamp}`, 'json');
    triggerDownload(blob, filename);
    return filename;
  }

  /* ==========================================================================
   * 6. OCR STRUCTURED CONTENT EXPORTERS (Executive Document Design + edzone)
   * ========================================================================== */
  function isAllCapsHeading(line) {
    const letters = line.replace(/[^A-Za-z]/g, '');
    return letters.length >= 4 && line.length <= 96 && letters === letters.toUpperCase();
  }

  function isLetterheadLine(line, idx) {
    if (idx > 5 || line.length > 72) return false;
    return /^(republic of|province of|city of|municipality of|barangay|brgy\.?|office of|department of|college|university|bureau of)/i.test(line);
  }

  function parseStructuredBlocks(rawText) {
    const lines = String(rawText || '').split(/\r?\n/).map((l) => l.trim());
    const blocks = [];
    let listBuf = null;
    let paraBuf = [];
    let seenBody = false;
    const sigCandidates = [];

    const flushPara = () => {
      if (paraBuf.length) {
        blocks.push({ type: 'paragraph', text: paraBuf.join(' ') });
        paraBuf = [];
        seenBody = true;
      }
    };
    const flushList = () => {
      if (listBuf) {
        blocks.push(listBuf);
        listBuf = null;
        seenBody = true;
      }
    };

    const sigRoleRe = /\b(employee|approved\s+by|prepared\s+by|reviewed\s+by|noted\s+by|checked\s+by|received\s+by|certified\s+by|signature)\b/i;

    lines.forEach((line, idx) => {
      if (!line) {
        flushPara();
        flushList();
        return;
      }
      // Capture bottom signature labels cleanly (e.g., "Employee Approved By")
      if (idx >= Math.max(0, lines.length - 5) && sigRoleRe.test(line) && line.length <= 64) {
        flushPara();
        flushList();
        const matches = line.match(/(?:Employee|Approved\s+By|Prepared\s+By|Reviewed\s+By|Noted\s+By|Checked\s+By|Received\s+By|Certified\s+By)/gi);
        if (matches && matches.length) {
          matches.forEach((m) => sigCandidates.push({ role: m.replace(/\s+/g, ' ').trim(), name: '' }));
        } else {
          sigCandidates.push({ role: line, name: '' });
        }
        return;
      }
      // Capture potential handwritten/printed name directly above signature line
      if (idx >= Math.max(0, lines.length - 6) && lines.slice(idx + 1).some((nl) => sigRoleRe.test(nl)) && isAllCapsHeading(line) && line.split(/\s+/).length <= 5) {
        flushPara();
        flushList();
        sigCandidates.push({ role: '', name: line });
        return;
      }
      if (!seenBody && isLetterheadLine(line, idx)) {
        flushPara();
        flushList();
        blocks.push({ type: 'letterhead', text: line });
        return;
      }
      const bulletMatch = line.match(/^(?:[•●▪◦■►]|e@|@|©|®|\*|-)\s+(.+)$/);
      if (bulletMatch) {
        flushPara();
        if (!listBuf || listBuf.type !== 'bullets') {
          flushList();
          listBuf = { type: 'bullets', items: [] };
        }
        listBuf.items.push(bulletMatch[1].trim());
        return;
      }
      const numMatch = line.match(/^\d{1,2}[.)]\s+(.+)$/);
      if (numMatch) {
        flushPara();
        if (!listBuf || listBuf.type !== 'numbered') {
          flushList();
          listBuf = { type: 'numbered', items: [] };
        }
        listBuf.items.push(numMatch[1].trim());
        return;
      }
      if (isAllCapsHeading(line)) {
        flushPara();
        flushList();
        blocks.push({ type: 'heading', text: line });
        seenBody = true;
        return;
      }
      flushList();
      paraBuf.push(line);
    });
    flushPara();
    flushList();

    // Pair captured signature names with roles cleanly
    if (sigCandidates.length) {
      const names = sigCandidates.filter((s) => s.name).map((s) => s.name);
      const roles = sigCandidates.filter((s) => s.role).map((s) => s.role);
      const sigCount = Math.max(roles.length, names.length);
      if (sigCount > 0) {
        const sigs = [];
        for (let i = 0; i < Math.min(3, sigCount); i++) {
          sigs.push({ name: names[i] || '', role: roles[i] || '' });
        }
        blocks.push({ type: 'signatures', items: sigs });
      }
    }

    return blocks;
  }

  function hasRealMultiColTable(table) {
    if (!Array.isArray(table) || !table.length) return false;
    const isBulletOnly = (s) => /^(?:•|●|▪|◦|■|►|@|e@|©|®|-|\*|·|\d+[.)])$/.test(String(s || '').trim());
    const multiRows = table.filter((r) => Array.isArray(r) && r.filter((c) => {
      const t = String(c || '').trim();
      return t && !isBulletOnly(t);
    }).length >= 2).length;
    if (multiRows < 3) return false;
    const joined = (table[0] || []).join(' ').trim().toLowerCase();
    if (joined === 'column 1 column 2') return false;
    return true;
  }

  function exportTableToExcel(table, baseName = 'OCR_Table', meta = {}) {
    if (!Array.isArray(table) || !table.length) {
      throw new Error('No table rows to export.');
    }
    const maxCols = Math.max(1, ...table.map((r) => (Array.isArray(r) ? r.length : 1)));
    const headerRow = table[0] || [];
    const dataRows = table.slice(1);
    const wmText = meta.showWatermark === false ? '' : String(meta.watermarkText || 'edzone').trim();

    const thHtml = Array.from({ length: maxCols }, (_, i) =>
      `<th>${escHtml(headerRow[i] ?? '')}</th>`
    ).join('');

    const bodyHtml = dataRows.map((row, ri) => {
      const bg = ri % 2 === 1 ? '#f8fafc' : '#ffffff';
      return `<tr>${Array.from({ length: maxCols }, (_, i) =>
        `<td style="background:${bg};">${escHtml(row[i] ?? '')}</td>`
      ).join('')}</tr>`;
    }).join('');

    const titleText = meta.title || baseName;
    const subText = [meta.docType, meta.date, wmText].filter(Boolean).join('  •  ');
    const wmRow = wmText ? `<tr><td colspan="${maxCols}" style="font-size:9pt;color:#64748b;border:none;padding-top:10px;">Generated with DocuSnap · ${escHtml(wmText)}</td></tr>` : '';

    const html = `\ufeff<html xmlns:o="urn:schemas-microsoft-com:office:office"
      xmlns:x="urn:schemas-microsoft-com:office:excel"
      xmlns="http://www.w3.org/TR/REC-html40">
      <head>
        <meta charset="utf-8"/>
        <style>
          table { border-collapse: collapse; font-family: Arial, sans-serif; font-size: 10.5pt; }
          .banner { background: #1e293b; color: #ffffff; font-size: 14pt; font-weight: bold; padding: 10px 12px; border: 1px solid #1e293b; text-align: left; }
          .sub { background: #eff6ff; color: #1e3a8a; font-size: 9.5pt; padding: 5px 12px; border: 1px solid #bfdbfe; text-align: left; }
          th { background: #2563eb; color: #ffffff; font-weight: bold; border: 1px solid #1d4ed8; padding: 7px 9px; text-align: left; }
          td { border: 1px solid #cbd5e1; padding: 6px 9px; vertical-align: top; color: #0f172a; }
        </style>
      </head>
      <body>
        <table>
          <thead>
            <tr><td class="banner" colspan="${maxCols}">${escHtml(titleText)}</td></tr>
            ${subText ? `<tr><td class="sub" colspan="${maxCols}">${escHtml(subText)}</td></tr>` : ''}
            <tr>${thHtml}</tr>
          </thead>
          <tbody>${bodyHtml}${wmRow}</tbody>
        </table>
      </body>
    </html>`;

    const blob = new Blob([html], { type: 'application/vnd.ms-excel;charset=utf-8' });
    const filename = safeFilename(baseName, 'xls');
    triggerDownload(blob, filename);
    return filename;
  }

  function exportTableToCSV(table, baseName = 'OCR_Table') {
    if (!Array.isArray(table) || !table.length) {
      throw new Error('No table rows to export.');
    }
    const maxCols = Math.max(1, ...table.map((r) => (Array.isArray(r) ? r.length : 1)));
    const lines = table.map((row) =>
      Array.from({ length: maxCols }, (_, i) => csvCell(row[i] ?? '')).join(',')
    );
    const blob = new Blob(['\ufeff' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
    const filename = safeFilename(baseName, 'csv');
    triggerDownload(blob, filename);
    return filename;
  }

  function renderBlocksToHtml(blocks, logos = null) {
    const hasLogos = logos && (logos.left || logos.right);
    const letterheadLines = [];
    const rest = [];
    let collectingHeader = true;

    for (const b of blocks) {
      if (collectingHeader && b.type === 'letterhead') {
        letterheadLines.push(b.text);
      } else {
        collectingHeader = false;
        rest.push(b);
      }
    }

    let htmlParts = [];
    if (letterheadLines.length || hasLogos) {
      const centerText = letterheadLines
        .map((ln) => `<div style="text-align:center;font-size:10.5pt;color:#0f172a;font-weight:bold;line-height:1.4;">${escHtml(ln)}</div>`)
        .join('');
      if (hasLogos) {
        htmlParts.push(`
          <table style="width:100%;border-collapse:collapse;margin-bottom:14pt;">
            <tr>
              <td style="width:68pt;text-align:left;vertical-align:middle;padding:0 6pt 0 0;">
                ${logos.left ? `<img src="${logos.left}" alt="Left seal" style="width:60pt;height:auto;max-height:68pt;display:block;" />` : ''}
              </td>
              <td style="text-align:center;vertical-align:middle;padding:0 6pt;">${centerText}</td>
              <td style="width:68pt;text-align:right;vertical-align:middle;padding:0 0 0 6pt;">
                ${logos.right ? `<img src="${logos.right}" alt="Right seal" style="width:60pt;height:auto;max-height:68pt;display:block;margin-left:auto;" />` : ''}
              </td>
            </tr>
          </table>`);
      } else {
        htmlParts.push(`<div style="margin-bottom:14pt;">${centerText}</div>`);
      }
    }

    rest.forEach((b) => {
      if (b.type === 'letterhead') {
        htmlParts.push(`<div style="text-align:center;font-size:10.5pt;color:#0f172a;font-weight:bold;line-height:1.4;">${escHtml(b.text)}</div>`);
      } else if (b.type === 'heading') {
        htmlParts.push(`<h2 style="font-size:12pt;font-weight:bold;color:#0f172a;text-align:center;margin:20pt 0 14pt 0;letter-spacing:0.02em;">${escHtml(b.text)}</h2>`);
      } else if (b.type === 'bullets') {
        htmlParts.push(`<ul style="margin:6pt 0 12pt 24pt;padding:0;color:#0f172a;font-size:11pt;line-height:1.6;">` +
          b.items.map((it) => `<li style="margin-bottom:10pt;">${escHtml(it)}</li>`).join('') + `</ul>`);
      } else if (b.type === 'numbered') {
        htmlParts.push(`<ol style="margin:6pt 0 12pt 24pt;padding:0;color:#0f172a;font-size:11pt;line-height:1.6;">` +
          b.items.map((it) => `<li style="margin-bottom:10pt;">${escHtml(it)}</li>`).join('') + `</ol>`);
      } else if (b.type === 'signatures') {
        const w = (100 / b.items.length).toFixed(1);
        htmlParts.push(`<table style="width:100%;border-collapse:collapse;margin-top:44pt;font-size:10.5pt;color:#0f172a;"><tr>` +
          b.items.map((s) =>
            `<td style="width:${w}%;text-align:center;padding:0 18pt;vertical-align:bottom;">` +
            `<div style="font-weight:bold;min-height:18pt;margin-bottom:2pt;">${escHtml(s.name || ' ')}</div>` +
            `<div style="border-top:1pt solid #0f172a;padding-top:5pt;color:#334155;">${escHtml(s.role || ' ')}</div>` +
            `</td>`
          ).join('') + `</tr></table>`);
      } else {
        htmlParts.push(`<p style="margin:0 0 10pt 0;line-height:1.55;font-size:11pt;color:#0f172a;text-align:left;">${escHtml(b.text)}</p>`);
      }
    });

    return htmlParts.join('\n');
  }

  function exportTextToWord({ title = 'Extracted Document', docType = '', date = '', text = '', table = null, logos = null, includeTable = false, showWatermark = true, watermarkText = 'edzone' } = {}) {
    const cleanText = String(text || '').trim();
    const realTable = includeTable && hasRealMultiColTable(table);
    if (!cleanText && !realTable) {
      throw new Error('No extracted text or table to export.');
    }

    const wmText = showWatermark === false ? '' : String(watermarkText || 'edzone').trim();
    const blocks = parseStructuredBlocks(cleanText);
    const hasLetterhead = blocks.some((b) => b.type === 'letterhead' || b.type === 'heading') || (logos && (logos.left || logos.right));
    const bodyHtml = renderBlocksToHtml(blocks, logos);

    // Only show generic file-ID header when the document does NOT already have its own letterhead/title
    const headerHtml = hasLetterhead ? '' : `
        <table style="width:100%;border-collapse:collapse;border-top:4pt solid #2563eb;border-bottom:1pt solid #cbd5e1;background:#f8fafc;margin-bottom:14pt;">
          <tr>
            <td style="padding:10pt 12pt;vertical-align:middle;">
              <div style="font-size:15pt;font-weight:bold;color:#0f172a;">${escHtml(title)}</div>
              <div style="font-size:9.5pt;color:#475569;margin-top:3pt;">${escHtml([date, wmText].filter(Boolean).join('  •  '))}</div>
            </td>
            <td style="padding:10pt 12pt;text-align:right;vertical-align:middle;width:120pt;">
              ${docType ? `<span style="display:inline-block;background:#2563eb;color:#ffffff;font-weight:bold;font-size:9pt;padding:4pt 9pt;text-transform:uppercase;">${escHtml(docType)}</span>` : ''}
            </td>
          </tr>
        </table>`;

    let tableHtml = '';
    if (realTable) {
      const maxCols = Math.max(1, ...table.map((r) => r.length));
      tableHtml = `
        <table style="width:100%;border-collapse:collapse;font-size:10pt;margin-top:14pt;">
          <thead><tr>${Array.from({ length: maxCols }, (_, i) =>
            `<th style="background:#2563eb;color:#ffffff;border:1px solid #1d4ed8;padding:6pt 7pt;text-align:left;">${escHtml(table[0][i] ?? '')}</th>`
          ).join('')}</tr></thead>
          <tbody>${table.slice(1).map((r, ri) =>
            `<tr style="background:${ri % 2 === 1 ? '#f8fafc' : '#ffffff'};">${Array.from({ length: maxCols }, (_, i) =>
              `<td style="border:1px solid #cbd5e1;padding:5pt 7pt;vertical-align:top;">${escHtml(r[i] ?? '')}</td>`
            ).join('')}</tr>`
          ).join('')}</tbody>
        </table>`;
    }

    const wmFooter = wmText
      ? `<div style="margin-top:32pt;border-top:0.5pt solid #e2e8f0;padding-top:6pt;text-align:right;font-size:8.5pt;color:#94a3b8;letter-spacing:0.06em;">${escHtml(wmText)} · DocuSnap</div>`
      : '';

    const html = `\ufeff<html xmlns:o="urn:schemas-microsoft-com:office:office"
      xmlns:w="urn:schemas-microsoft-com:office:word"
      xmlns="http://www.w3.org/TR/REC-html40">
      <head>
        <meta charset="utf-8"/>
        <title>${escHtml(title)}</title>
        <!--[if gte mso 9]><xml><w:WordDocument><w:View>Print</w:View><w:Zoom>100</w:Zoom></w:WordDocument></xml><![endif]-->
        <style>
          @page { size: A4 portrait; margin: 20mm 22mm; }
          body { font-family: "Times New Roman", Georgia, Arial, sans-serif; color: #0f172a; margin: 0; }
        </style>
      </head>
      <body>
        ${headerHtml}
        ${bodyHtml}
        ${tableHtml}
        ${wmFooter}
      </body>
    </html>`;

    const blob = new Blob([html], { type: 'application/msword;charset=utf-8' });
    const filename = safeFilename(title || 'Extracted_Document', 'doc');
    triggerDownload(blob, filename);
    return filename;
  }

  function exportTextToPDF({ title = 'Extracted Document', docType = '', date = '', text = '', showWatermark = true, watermarkText = 'edzone' } = {}) {
    const cleanText = String(text || '').trim();
    if (!cleanText) throw new Error('No extracted text to export.');

    const blocks = parseStructuredBlocks(cleanText);
    const pageW = 595.28;
    const pageH = 841.89;
    const margin = 42;
    const maxW = pageW - margin * 2;
    const wmText = showWatermark === false ? '' : pdfSanitize(watermarkText || 'edzone').trim();

    // Flatten structured blocks into styled drawable rows
    const drawRows = [];
    const wrapLine = (txt, width, size, bold) => {
      const s = pdfSanitize(txt).trim();
      if (!s) return [];
      const words = s.split(/\s+/);
      const out = [];
      let cur = '';
      for (const w of words) {
        const cand = cur ? `${cur} ${w}` : w;
        if (approxTextWidth(cand, size, bold) <= width) cur = cand;
        else { if (cur) out.push(cur); cur = w; }
      }
      if (cur) out.push(cur);
      return out;
    };

    blocks.forEach((b) => {
      if (b.type === 'letterhead') {
        wrapLine(b.text, maxW, 10, true).forEach((ln) =>
          drawRows.push({ kind: 'letterhead', text: ln, h: 14, size: 10, bold: true })
        );
      } else if (b.type === 'heading') {
        drawRows.push({ kind: 'space', h: 8 });
        wrapLine(b.text, maxW, 11.5, true).forEach((ln) =>
          drawRows.push({ kind: 'heading', text: ln, h: 17, size: 11.5, bold: true })
        );
        drawRows.push({ kind: 'rule', h: 7 });
      } else if (b.type === 'bullets') {
        b.items.forEach((it) => {
          const lines = wrapLine(it, maxW - 18, 10.2, false);
          lines.forEach((ln, li) =>
            drawRows.push({ kind: li === 0 ? 'bullet-first' : 'bullet-cont', text: ln, h: 14.5, size: 10.2, bold: false })
          );
          drawRows.push({ kind: 'space', h: 3 });
        });
      } else if (b.type === 'numbered') {
        b.items.forEach((it, idx) => {
          const lines = wrapLine(it, maxW - 22, 10.2, false);
          lines.forEach((ln, li) =>
            drawRows.push({ kind: li === 0 ? 'num-first' : 'bullet-cont', num: `${idx + 1}.`, text: ln, h: 14.5, size: 10.2, bold: false })
          );
          drawRows.push({ kind: 'space', h: 3 });
        });
      } else {
        wrapLine(b.text, maxW, 10.2, false).forEach((ln) =>
          drawRows.push({ kind: 'paragraph', text: ln, h: 14.5, size: 10.2, bold: false })
        );
        drawRows.push({ kind: 'space', h: 7 });
      }
    });

    // Paginate by height
    const pages = [];
    let curPage = [];
    let availH = pageH - margin * 2 - 74;
    for (const row of drawRows) {
      if (availH - row.h < 18 && curPage.length) {
        pages.push(curPage);
        curPage = [];
        availH = pageH - margin * 2 - 26;
      }
      curPage.push(row);
      availH -= row.h;
    }
    if (curPage.length || !pages.length) pages.push(curPage);

    const enc = new TextEncoder();
    const chunks = [];
    let byteOffset = 0;
    const objOffsets = [0];
    const pushBytes = (arr) => { chunks.push(arr); byteOffset += arr.byteLength; };
    const pushStr = (s) => pushBytes(enc.encode(s));
    const objs = [];
    const reserve = () => { objs.push(null); return objs.length; };
    const writeObj = (id, parts) => {
      objOffsets[id] = byteOffset;
      pushStr(`${id} 0 obj\n`);
      for (const p of parts) typeof p === 'string' ? pushStr(p) : pushBytes(p);
      pushStr('\nendobj\n');
    };

    pushStr('%PDF-1.4\n%\xFF\xFF\xFF\xFF\n');
    const catalogId = reserve();
    const pagesId = reserve();
    const f1 = reserve();
    const f2 = reserve();
    const pageIds = pages.map(() => reserve());
    const contentIds = pages.map(() => reserve());

    writeObj(catalogId, [`<< /Type /Catalog /Pages ${pagesId} 0 R >>`]);
    writeObj(pagesId, [`<< /Type /Pages /Kids [${pageIds.map((i) => `${i} 0 R`).join(' ')}] /Count ${pages.length} >>`]);
    writeObj(f1, [`<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>`]);
    writeObj(f2, [`<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>`]);

    pages.forEach((prows, pIdx) => {
      const cmds = [];
      // Top blue accent bar
      cmds.push(`q 0.145 0.388 0.922 rg 0 ${(pageH - 6).toFixed(2)} ${pageW.toFixed(2)} 6 re f Q`);

      // Subtle diagonal watermark behind text
      if (wmText) {
        const wmSize = 54;
        const wmW = approxTextWidth(wmText, wmSize, true);
        const rad = 0.61;
        const cos = Math.cos(rad);
        const sin = Math.sin(rad);
        const tx = pageW / 2 - (wmW / 2) * cos + (wmSize * 0.3) * sin;
        const ty = pageH / 2 - (wmW / 2) * sin - (wmSize * 0.3) * cos;
        cmds.push(
          `q BT /F2 ${wmSize} Tf 0.89 0.91 0.94 rg ` +
          `${cos.toFixed(4)} ${sin.toFixed(4)} ${(-sin).toFixed(4)} ${cos.toFixed(4)} ${tx.toFixed(2)} ${ty.toFixed(2)} Tm ` +
          `(${pdfEscape(wmText)}) Tj ET Q`
        );
      }

      let y = pageH - margin;
      if (pIdx === 0) {
        // Header box
        cmds.push(`q 0.96 0.97 0.99 rg ${margin} ${(y - 54).toFixed(2)} ${maxW.toFixed(2)} 54 re f Q`);
        cmds.push(`q 0.6 w 0.80 0.84 0.89 RG ${margin} ${(y - 54).toFixed(2)} ${maxW.toFixed(2)} 54 re S Q`);
        const tText = wrapLine(title || 'Extracted Document', maxW - 140, 13.5, true)[0] || 'Extracted Document';
        cmds.push(`BT /F2 13.5 Tf 0.06 0.09 0.16 rg ${(margin + 12).toFixed(2)} ${(y - 23).toFixed(2)} Td (${pdfEscape(tText)}) Tj ET`);
        const sub = [date, wmText].filter(Boolean).join('  |  ');
        if (sub) {
          cmds.push(`BT /F1 8.5 Tf 0.35 0.42 0.50 rg ${(margin + 12).toFixed(2)} ${(y - 39).toFixed(2)} Td (${pdfEscape(sub)}) Tj ET`);
        }
        if (docType) {
          const bLabel = pdfSanitize(docType).toUpperCase();
          const bw = Math.max(58, approxTextWidth(bLabel, 8, true) + 16);
          const bx = pageW - margin - bw - 12;
          const by = y - 34;
          cmds.push(`q 0.145 0.388 0.922 rg ${bx.toFixed(2)} ${by.toFixed(2)} ${bw.toFixed(2)} 19 re f Q`);
          cmds.push(`BT /F2 8 Tf 1 1 1 rg ${(bx + (bw - approxTextWidth(bLabel, 8, true)) / 2).toFixed(2)} ${(by + 6.5).toFixed(2)} Td (${pdfEscape(bLabel)}) Tj ET`);
        }
        y -= 72;
      }

      for (const row of prows) {
        if (row.kind === 'letterhead') {
          const w = approxTextWidth(row.text, row.size, true);
          cmds.push(`BT /F2 ${row.size} Tf 0.20 0.25 0.33 rg ${(pageW / 2 - w / 2).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        } else if (row.kind === 'heading') {
          const w = approxTextWidth(row.text, row.size, true);
          cmds.push(`BT /F2 ${row.size} Tf 0.08 0.12 0.20 rg ${(pageW / 2 - w / 2).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        } else if (row.kind === 'rule') {
          cmds.push(`q 0.7 w 0.78 0.82 0.87 RG ${margin} ${(y + 4).toFixed(2)} m ${(pageW - margin).toFixed(2)} ${(y + 4).toFixed(2)} l S Q`);
        } else if (row.kind === 'bullet-first') {
          cmds.push(`q 0.145 0.388 0.922 rg ${(margin + 6).toFixed(2)} ${(y + 3).toFixed(2)} 3 3 re f Q`);
          cmds.push(`BT /F1 ${row.size} Tf 0.08 0.11 0.16 rg ${(margin + 16).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        } else if (row.kind === 'num-first') {
          cmds.push(`BT /F2 ${row.size} Tf 0.145 0.388 0.922 rg ${(margin + 4).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.num)}) Tj ET`);
          cmds.push(`BT /F1 ${row.size} Tf 0.08 0.11 0.16 rg ${(margin + 20).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        } else if (row.kind === 'bullet-cont') {
          cmds.push(`BT /F1 ${row.size} Tf 0.08 0.11 0.16 rg ${(margin + 16).toFixed(2)} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        } else if (row.kind === 'paragraph') {
          cmds.push(`BT /F1 ${row.size} Tf 0.08 0.11 0.16 rg ${margin} ${y.toFixed(2)} Td (${pdfEscape(row.text)}) Tj ET`);
        }
        y -= row.h;
      }

      if (wmText) {
        cmds.push(`BT /F1 7.5 Tf 0.50 0.56 0.64 rg ${margin} ${margin - 18} Td (${pdfEscape(wmText + '  |  DocuSnap')}) Tj ET`);
      }
      const pgLabel = `Page ${pIdx + 1} of ${pages.length}`;
      cmds.push(`BT /F1 7.5 Tf 0.48 0.54 0.62 rg ${pageW - margin - approxTextWidth(pgLabel, 7.5, false)} ${margin - 18} Td (${pdfEscape(pgLabel)}) Tj ET`);

      const streamBytes = enc.encode(cmds.join('\n'));
      writeObj(contentIds[pIdx], [`<< /Length ${streamBytes.length} >>\nstream\n`, streamBytes, '\nendstream']);
      writeObj(pageIds[pIdx], [
        `<< /Type /Page /Parent ${pagesId} 0 R /MediaBox [0 0 ${pageW.toFixed(2)} ${pageH.toFixed(2)}] ` +
        `/Resources << /Font << /F1 ${f1} 0 R /F2 ${f2} 0 R >> >> /Contents ${contentIds[pIdx]} 0 R >>`
      ]);
    });

    const xrefOff = byteOffset;
    pushStr(`xref\n0 ${objs.length + 1}\n0000000000 65535 f \n`);
    for (let id = 1; id <= objs.length; id++) {
      pushStr(`${String(objOffsets[id]).padStart(10, '0')} 00000 n \n`);
    }
    pushStr(`trailer\n<< /Size ${objs.length + 1} /Root ${catalogId} 0 R >>\nstartxref\n${xrefOff}\n%%EOF`);

    const blob = new Blob(chunks, { type: 'application/pdf' });
    const filename = safeFilename(title || 'Extracted_Document', 'pdf');
    triggerDownload(blob, filename);
    return filename;
  }

  function exportTextToTXT({ title = 'Extracted Document', docType = '', date = '', text = '', showWatermark = true, watermarkText = 'edzone' } = {}) {
    const body = String(text || '').trim();
    if (!body) throw new Error('No extracted text to export.');
    const wmText = showWatermark === false ? '' : String(watermarkText || 'edzone').trim();
    const header = [title, [docType, date].filter(Boolean).join(' · '), '='.repeat(40), ''].filter(Boolean).join('\n');
    const footer = wmText ? `\n\n---\n${wmText} · DocuSnap` : '';
    const blob = new Blob(['\ufeff' + header + '\n' + body + footer], { type: 'text/plain;charset=utf-8' });
    const filename = safeFilename(title || 'Extracted_Document', 'txt');
    triggerDownload(blob, filename);
    return filename;
  }

  function exportTextToHTML({ title = 'Extracted Document', docType = '', date = '', text = '', table = null, logos = null, includeTable = false, showWatermark = true, watermarkText = 'edzone' } = {}) {
    const cleanText = String(text || '').trim();
    const realTable = includeTable && hasRealMultiColTable(table);
    if (!cleanText && !realTable) {
      throw new Error('No extracted text or table to export.');
    }
    const wmText = showWatermark === false ? '' : String(watermarkText || 'edzone').trim();
    const blocks = parseStructuredBlocks(cleanText);
    const hasLetterhead = blocks.some((b) => b.type === 'letterhead' || b.type === 'heading') || (logos && (logos.left || logos.right));
    const bodyHtml = renderBlocksToHtml(blocks, logos);
    let tableHtml = '';
    if (realTable) {
      const maxCols = Math.max(1, ...table.map((r) => r.length));
      tableHtml = `<table class="data"><thead><tr>${Array.from({ length: maxCols }, (_, i) => `<th>${escHtml(table[0][i] ?? '')}</th>`).join('')}</tr></thead>` +
        `<tbody>${table.slice(1).map((r) => `<tr>${Array.from({ length: maxCols }, (_, i) => `<td>${escHtml(r[i] ?? '')}</td>`).join('')}</tr>`).join('')}</tbody></table>`;
    }
    const headBlock = hasLetterhead ? '' : `<div class="doc-head"><div><h1>${escHtml(title)}</h1><div class="doc-meta">${escHtml([date, wmText].filter(Boolean).join(' · '))}</div></div>${docType ? `<span class="badge">${escHtml(docType)}</span>` : ''}</div>`;
    const html = `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>${escHtml(title)}</title>
<style>
  body{font-family:"Times New Roman",Georgia,Arial,sans-serif;background:#f1f5f9;margin:0;padding:24px 12px;color:#0f172a;}
  .sheet{max-width:800px;margin:0 auto;background:#ffffff;border-radius:6px;box-shadow:0 6px 24px rgba(15,23,42,.08);padding:34px 40px;position:relative;overflow:hidden;}
  .doc-head{display:flex;justify-content:space-between;align-items:center;gap:12px;border-bottom:1px solid #cbd5e1;padding-bottom:12px;margin-bottom:18px;}
  .doc-head h1{font-size:20px;margin:0 0 3px;}
  .doc-meta{color:#475569;font-size:12.5px;}
  .badge{background:#2563eb;color:#fff;font-size:11px;font-weight:bold;padding:4px 10px;border-radius:4px;text-transform:uppercase;white-space:nowrap;}
  table.data{width:100%;border-collapse:collapse;margin-top:16px;font-size:13px;}
  table.data th{background:#2563eb;color:#fff;border:1px solid #1d4ed8;padding:7px 9px;text-align:left;}
  table.data td{border:1px solid #cbd5e1;padding:6px 9px;}
  table.data tr:nth-child(even) td{background:#f8fafc;}
  footer{margin-top:28px;border-top:1px solid #e2e8f0;padding-top:8px;font-size:11px;color:#94a3b8;text-align:right;letter-spacing:.06em;}
  @media print{body{background:#fff;padding:0;}.sheet{box-shadow:none;border-radius:0;}}
</style></head><body><div class="sheet">${headBlock}${bodyHtml}${tableHtml}${wmText ? `<footer>${escHtml(wmText)} · DocuSnap</footer>` : ''}</div></body></html>`;
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
    const filename = safeFilename(title || 'Extracted_Document', 'html');
    triggerDownload(blob, filename);
    return filename;
  }

  window.docuExporters = {
    exportToPDF,
    exportToWord,
    exportToExcel,
    exportToCSV,
    exportToHTML,
    exportBackupJSON,
    exportTableToExcel,
    exportTableToCSV,
    exportTextToWord,
    exportTextToPDF,
    exportTextToTXT,
    exportTextToHTML,
    buildDocumentHTML,
    getGridDims,
    buildReportFilename
  };
})();
