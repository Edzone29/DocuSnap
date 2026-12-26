/* DocuSnap — Zero-Encoding Offline Photo-to-Text Converter (edzone) */

(function () {
  'use strict';

  const db = window.docuDB;
  const exporters = window.docuExporters;

  const $ = (id) => document.getElementById(id);
  const todayISO = () => new Date().toISOString().slice(0, 10);
  const uid = () => `scan_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;

  function escHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  let settings = { ...window.DOCUSNAP_DEFAULTS.DEFAULT_SETTINGS };
  let history = [];
  let ocrState = {
    id: '',
    available: false,
    mode: 'none', // 'local' | 'server' | 'none'
    imageDataUrl: '',
    imageName: 'scanned_document',
    detectedFormat: 'word',
    detectedDocType: 'General Document',
    reason: '',
    confidence: 0,
    text: '',
    table: [],
    logos: { left: null, right: null }
  };

  function showToast(message, type = 'info') {
    const container = $('toastContainer');
    const el = document.createElement('div');
    el.className = `toast ${type}`;
    el.textContent = message;
    container.appendChild(el);
    setTimeout(() => {
      el.style.opacity = '0';
      el.style.transition = 'opacity 0.2s';
      setTimeout(() => el.remove(), 220);
    }, 2600);
  }

  function applyTheme(theme) {
    const t = theme === 'dark' ? 'dark' : 'light';
    document.documentElement.setAttribute('data-theme', t);
    const moon = $('iconThemeMoon');
    const sun = $('iconThemeSun');
    if (moon && sun) {
      moon.style.display = t === 'light' ? 'block' : 'none';
      sun.style.display = t === 'light' ? 'none' : 'block';
    }
  }

  function switchTab(tabName) {
    document.querySelectorAll('.tab-panel').forEach((p) => {
      p.classList.toggle('active', p.id === `tab-${tabName}`);
    });
    document.querySelectorAll('.nav-item').forEach((n) => {
      n.classList.toggle('active', n.dataset.tab === tabName);
    });
    if (tabName === 'history') renderHistory();
    if (tabName === 'settings') renderSettingsForm();
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  function setOcrProgress(show, label = '', pct = 0) {
    const wrap = $('ocrProgressWrap');
    if (!wrap) return;
    wrap.style.display = show ? 'block' : 'none';
    if (!show) return;
    const clamped = Math.max(0, Math.min(100, Number(pct) || 0));
    $('ocrProgressText').textContent = label || 'Scanning...';
    $('ocrProgressPct').textContent = `${clamped}%`;
    $('ocrProgressFill').style.width = `${clamped}%`;
  }

  function formatLabel(fmt) {
    if (fmt === 'excel') return 'Excel (.xls)';
    if (fmt === 'word') return 'Word (.doc)';
    return 'PDF (.pdf)';
  }

  function setOcrView(mode) {
    const isTable = mode === 'table';
    $('btnViewTable').classList.toggle('active', isTable);
    $('btnViewText').classList.toggle('active', !isTable);
    $('ocrTableEditor').style.display = isTable ? 'block' : 'none';
    $('tableEditButtons').style.display = isTable ? 'flex' : 'none';
    $('ocrTextEditor').style.display = isTable ? 'none' : 'block';
  }

  function fileToDataUrl(file, maxDim = 2200, quality = 0.90) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onerror = () => reject(new Error('Could not read image file.'));
      reader.onload = () => {
        const img = new Image();
        img.onerror = () => reject(new Error('Unsupported image format.'));
        img.onload = () => {
          let w = img.naturalWidth || img.width;
          let h = img.naturalHeight || img.height;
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
          resolve(canvas.toDataURL('image/jpeg', quality));
        };
        img.src = reader.result;
      };
      reader.readAsDataURL(file);
    });
  }

  /* ==================== OCR ENGINE CHECK ==================== */
  async function checkOcrHealth() {
    const banner = $('ocrStatusBanner');
    const txt = $('ocrStatusText');
    const localOk = Boolean(window.docuLocalOCR && window.docuLocalOCR.isAvailable());

    // Only probe external Python server when running in a regular browser (not inside APK)
    if (!window.DocuSnapAndroid && (window.location.protocol === 'http:' || window.location.protocol === 'https:')) {
      try {
        const res = await fetch('/api/health', { cache: 'no-store' });
        if (res.ok) {
          const data = await res.json();
          const ocr = data.ocr || {};
          if (ocr.available) {
            ocrState.available = true;
            ocrState.mode = 'server';
            banner.className = 'ocr-status-banner ready';
            const langs = (ocr.langs && ocr.langs.length) ? ` (${ocr.langs.join(', ')})` : '';
            txt.textContent = `Offline OCR ready: ${ocr.version || 'Tesseract'}${langs}`;
            return;
          }
        }
      } catch (_) {}
    }

    // Built-in in-app tesseract.js OCR (works 100% standalone inside APK!)
    if (localOk) {
      ocrState.available = true;
      ocrState.mode = 'local';
      banner.className = 'ocr-status-banner ready';
      txt.textContent = 'Offline OCR ready (built-in engine, no server needed)';
      return;
    }

    ocrState.available = false;
    ocrState.mode = 'none';
    banner.className = 'ocr-status-banner missing';
    txt.textContent = 'OCR engine unavailable. Reload the app to initialize it.';
  }

  /* ==================== TABLE EDITOR ==================== */
  function renderOcrTable() {
    const tbl = $('ocrTable');
    const rows = Array.isArray(ocrState.table) && ocrState.table.length
      ? ocrState.table
      : [['Column 1', 'Column 2'], ['', '']];
    const maxCols = Math.max(1, ...rows.map((r) => (Array.isArray(r) ? r.length : 1)));
    ocrState.table = rows.map((r) => {
      const copy = Array.isArray(r) ? r.slice() : [String(r || '')];
      while (copy.length < maxCols) copy.push('');
      return copy;
    });

    const thead = `<thead><tr><th class="ocr-row-num">#</th>` +
      ocrState.table[0].map((val, c) =>
        `<th><input type="text" data-r="0" data-c="${c}" value="${escHtml(val)}" placeholder="Header ${c + 1}" /></th>`
      ).join('') + `<th class="ocr-row-del" aria-label="Row actions"></th></tr></thead>`;

    const tbody = `<tbody>` +
      ocrState.table.slice(1).map((row, ri) => {
        const r = ri + 1;
        return `<tr><td class="ocr-row-num">${r}</td>` +
          row.map((val, c) =>
            `<td><input type="text" data-r="${r}" data-c="${c}" value="${escHtml(val)}" /></td>`
          ).join('') +
          `<td class="ocr-row-del"><button type="button" data-del-row="${r}" aria-label="Delete row ${r}">×</button></td></tr>`;
      }).join('') + `</tbody>`;

    tbl.innerHTML = thead + tbody;
  }

  /* ==================== SCAN & AUTO-SAVE ==================== */
  async function saveCurrentScanToHistory() {
    if (!ocrState.imageDataUrl) return;
    const title = $('ocrTitle').value.trim() || ocrState.imageName || `${ocrState.detectedDocType}_${todayISO()}`;
    const record = {
      id: ocrState.id || uid(),
      type: $('ocrDocType').value.trim() || ocrState.detectedDocType || 'Document',
      title,
      date: todayISO(),
      text: $('ocrTextarea').value || ocrState.text || '',
      table: ocrState.table || [],
      logos: ocrState.logos || { left: null, right: null },
      detectedFormat: ocrState.detectedFormat || 'word',
      confidence: ocrState.confidence || 0,
      reason: ocrState.reason || '',
      photos: [{ id: 'src', dataUrl: ocrState.imageDataUrl, name: `${title}.jpg`, caption: title }]
    };
    ocrState.id = record.id;
    await db.saveReport(record);
    await refreshHistory();
  }

  async function runScan() {
    if (!ocrState.imageDataUrl) return;
    const psm = Number($('scanPsm').value) || 3;

    $('ocrResultCard').style.display = 'block';
    $('ocrSourceImg').src = ocrState.imageDataUrl;
    $('btnReScan').disabled = false;

    if (!ocrState.available) {
      $('ocrDetectedBadge').textContent = 'OCR unavailable';
      $('ocrDetectedReason').textContent = 'Refresh status above or try reloading the app.';
      $('ocrMetaSummary').textContent = '—';
      renderOcrTable();
      return;
    }

    $('ocrDetectedBadge').textContent = 'Reading photo...';
    $('ocrDetectedReason').textContent = 'Extracting text and table columns offline.';
    $('ocrMetaSummary').textContent = 'Working';
    setOcrProgress(true, 'Starting offline OCR...', 8);

    try {
      let data;
      if (ocrState.mode === 'server') {
        setOcrProgress(true, 'Scanning with Tesseract...', 50);
        const res = await fetch('/api/ocr', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ image: ocrState.imageDataUrl, psm })
        });
        data = await res.json();
        if (!res.ok || !data.ok) throw new Error(data.error || 'Scan failed');
      } else {
        data = await window.docuLocalOCR.scanImage(ocrState.imageDataUrl, {
          psm,
          onProgress: (status, pct) => {
            const label = status === 'recognizing text'
              ? 'Reading text...'
              : status === 'loading language traineddata'
                ? 'Loading English model...'
                : status === 'initializing api' || status === 'loading tesseract core'
                  ? 'Starting OCR engine...'
                  : String(status);
            setOcrProgress(true, label, pct === null ? 25 : pct);
          }
        });
      }

      setOcrProgress(true, 'Done', 100);
      setTimeout(() => setOcrProgress(false), 500);

      ocrState.id = uid();
      ocrState.detectedFormat = data.detectedFormat || 'word';
      ocrState.detectedDocType = data.detectedDocType || 'Document';
      ocrState.reason = data.reason || '';
      ocrState.confidence = data.confidence || 0;
      ocrState.text = data.text || '';
      ocrState.logos = data.logos || { left: null, right: null };
      ocrState.table = (Array.isArray(data.table) && data.table.length)
        ? data.table
        : (ocrState.text ? ocrState.text.split(/\n+/).map((ln) => [ln]) : [['']]);

      $('ocrDetectedBadge').textContent = `Best match: ${formatLabel(ocrState.detectedFormat)}`;
      $('ocrMetaSummary').textContent = `${ocrState.detectedDocType} · ${ocrState.confidence}% confidence`;
      $('ocrDetectedReason').textContent = ocrState.reason;
      $('btnDownloadRecommended').textContent = `Download ${formatLabel(ocrState.detectedFormat)}`;
      $('ocrDocType').value = ocrState.detectedDocType;
      if (!$('ocrTitle').value.trim()) {
        $('ocrTitle').value = `${ocrState.detectedDocType.replace(/[^a-zA-Z0-9]+/g, '_')}_${todayISO()}`;
      }
      $('ocrTextarea').value = ocrState.text;
      renderOcrTable();
      setOcrView(ocrState.detectedFormat === 'excel' ? 'table' : 'text');

      await saveCurrentScanToHistory();
      showToast('Converted and saved to History.', 'success');
    } catch (err) {
      setOcrProgress(false);
      $('ocrDetectedBadge').textContent = 'Scan failed';
      $('ocrDetectedReason').textContent = err.message || 'Unknown OCR error.';
      showToast('Scan error: ' + (err.message || 'Failed'), 'error');
    }
  }

  async function handleFile(file) {
    if (!file || !file.type.startsWith('image/')) return;
    try {
      const dataUrl = await fileToDataUrl(file);
      ocrState.imageDataUrl = dataUrl;
      ocrState.imageName = (file.name || `scan_${todayISO()}`).replace(/\.[^.]+$/, '');
      $('ocrTitle').value = ocrState.imageName;
      await runScan();
    } catch (err) {
      showToast(err.message || 'Could not open image.', 'error');
    }
  }

  /* ==================== EXPORTERS (ALL FORMATS) ==================== */
  function getExportPayload(override = null) {
    if (override) {
      return {
        title: override.title || 'DocuSnap_Scan',
        docType: override.type || '',
        date: override.date || todayISO(),
        text: override.text || '',
        table: override.table || [],
        logos: override.logos || null,
        includeTable: override.detectedFormat === 'excel',
        showWatermark: settings.showWatermark !== false,
        watermarkText: (settings.watermarkText || 'edzone').trim()
      };
    }
    return {
      title: $('ocrTitle').value.trim() || ocrState.imageName || 'DocuSnap_Scan',
      docType: $('ocrDocType').value.trim() || ocrState.detectedDocType || '',
      date: todayISO(),
      text: $('ocrTextarea').value || ocrState.text || '',
      table: ocrState.table || [],
      logos: ocrState.logos || null,
      includeTable: ocrState.detectedFormat === 'excel',
      showWatermark: settings.showWatermark !== false,
      watermarkText: (settings.watermarkText || 'edzone').trim()
    };
  }

  function exportFormat(format, override = null) {
    const p = getExportPayload(override);
    try {
      if (format === 'word') {
        const f = exporters.exportTextToWord(p);
        showToast(`Saved ${f}`, 'success');
      } else if (format === 'excel') {
        const tbl = (p.table && p.table.length) ? p.table : (p.text ? p.text.split(/\n+/).map((ln) => [ln]) : [['']]);
        const f = exporters.exportTableToExcel(tbl, p.title, p);
        showToast(`Saved ${f}`, 'success');
      } else if (format === 'csv') {
        const tbl = (p.table && p.table.length) ? p.table : (p.text ? p.text.split(/\n+/).map((ln) => [ln]) : [['']]);
        const f = exporters.exportTableToCSV(tbl, p.title);
        showToast(`Saved ${f}`, 'success');
      } else if (format === 'pdf') {
        const f = exporters.exportTextToPDF(p);
        showToast(`Saved ${f}`, 'success');
      } else if (format === 'html') {
        const f = exporters.exportTextToHTML(p);
        showToast(`Saved ${f}`, 'success');
      } else if (format === 'txt') {
        const f = exporters.exportTextToTXT(p);
        showToast(`Saved ${f}`, 'success');
      }
    } catch (err) {
      showToast(err.message || 'Export failed.', 'error');
    }
  }

  /* ==================== HISTORY TAB ==================== */
  async function refreshHistory() {
    history = await db.getAllReports();
    $('statScans').textContent = history.length;
    const types = Array.from(new Set(history.map((h) => h.type).filter(Boolean)));
    $('statTypes').textContent = types.length;

    const filter = $('libTypeFilter');
    const prev = filter.value;
    filter.innerHTML = `<option value="">All types</option>` + types.map((t) => `<option value="${escHtml(t)}">${escHtml(t)}</option>`).join('');
    filter.value = prev;
  }

  function renderHistory() {
    const q = $('libSearch').value.trim().toLowerCase();
    const typeFilter = $('libTypeFilter').value;
    const list = $('reportList');
    const empty = $('libraryEmpty');

    const items = history.filter((r) => {
      if (typeFilter && r.type !== typeFilter) return false;
      if (!q) return true;
      return `${r.title} ${r.type} ${r.date} ${r.text || ''}`.toLowerCase().includes(q);
    });

    list.innerHTML = '';
    empty.style.display = items.length ? 'none' : 'flex';

    items.forEach((r) => {
      const thumb = r.photos && r.photos[0] ? `<img src="${r.photos[0].dataUrl}" alt="" />` : 'No image';
      const card = document.createElement('div');
      card.className = 'report-card';
      card.innerHTML = `
        <div class="report-cover">
          ${thumb}
          <span class="report-type-pill">${escHtml(r.type || 'Scan')}</span>
          ${r.confidence ? `<span class="report-count-pill">${r.confidence}%</span>` : ''}
        </div>
        <div class="report-body">
          <h3 class="report-title">${escHtml(r.title || 'Untitled scan')}</h3>
          <div class="report-meta">${escHtml(r.date || '')}</div>
          ${r.text ? `<div class="report-meta" style="display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;">${escHtml(r.text.slice(0, 110))}</div>` : ''}
        </div>
        <div class="report-card-actions">
          <button type="button" class="btn btn-sm btn-primary" data-hist="open" data-id="${r.id}">Open</button>
          <button type="button" class="btn btn-sm" data-hist="word" data-id="${r.id}">Word</button>
          <button type="button" class="btn btn-sm" data-hist="excel" data-id="${r.id}">Excel</button>
          <button type="button" class="btn btn-sm" data-hist="pdf" data-id="${r.id}">PDF</button>
          <button type="button" class="btn btn-sm btn-danger" data-hist="delete" data-id="${r.id}">Delete</button>
        </div>
      `;
      list.appendChild(card);
    });
  }

  /* ==================== SETTINGS TAB ==================== */
  function renderSettingsForm() {
    $('sShowWatermark').checked = settings.showWatermark !== false;
    $('sWatermarkText').value = settings.watermarkText || 'edzone';
  }

  /* ==================== EVENTS ==================== */
  function bindEvents() {
    document.querySelectorAll('.nav-item').forEach((btn) => {
      btn.addEventListener('click', () => switchTab(btn.dataset.tab));
    });

    $('btnThemeToggle').addEventListener('click', async () => {
      settings.theme = settings.theme === 'dark' ? 'light' : 'dark';
      applyTheme(settings.theme);
      await db.saveSettings(settings);
    });

    $('btnCheckOcr').addEventListener('click', checkOcrHealth);
    $('btnScanCamera').addEventListener('click', () => $('inputScanCamera').click());
    $('btnScanGallery').addEventListener('click', () => $('inputScanGallery').click());
    $('inputScanCamera').addEventListener('change', (e) => {
      handleFile(e.target.files && e.target.files[0]);
      e.target.value = '';
    });
    $('inputScanGallery').addEventListener('change', (e) => {
      handleFile(e.target.files && e.target.files[0]);
      e.target.value = '';
    });
    $('btnReScan').addEventListener('click', runScan);

    // Drag & drop
    const dropZone = $('scanDropZone');
    ['dragenter', 'dragover'].forEach((evt) => {
      dropZone.addEventListener(evt, (e) => { e.preventDefault(); dropZone.classList.add('drag-over'); });
    });
    ['dragleave', 'drop'].forEach((evt) => {
      dropZone.addEventListener(evt, (e) => { e.preventDefault(); dropZone.classList.remove('drag-over'); });
    });
    dropZone.addEventListener('drop', (e) => {
      const f = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
      if (f) handleFile(f);
    });

    // Source image zoom
    $('ocrSourcePreview').addEventListener('click', () => {
      if (!ocrState.imageDataUrl) return;
      $('lightboxImg').src = ocrState.imageDataUrl;
      $('lightboxModal').classList.add('open');
    });
    $('btnCloseLightbox').addEventListener('click', () => $('lightboxModal').classList.remove('open'));
    $('lightboxModal').addEventListener('click', (e) => {
      if (e.target === $('lightboxModal')) $('lightboxModal').classList.remove('open');
    });

    // View toggle & table edit
    $('btnViewTable').addEventListener('click', () => setOcrView('table'));
    $('btnViewText').addEventListener('click', () => setOcrView('text'));

    $('ocrTable').addEventListener('input', (e) => {
      const r = Number(e.target.dataset.r);
      const c = Number(e.target.dataset.c);
      if (ocrState.table[r]) ocrState.table[r][c] = e.target.value;
    });
    $('ocrTable').addEventListener('click', (e) => {
      const del = e.target.closest('[data-del-row]');
      if (!del) return;
      const r = Number(del.dataset.delRow);
      if (r > 0 && ocrState.table.length > 2) {
        ocrState.table.splice(r, 1);
      } else if (r > 0 && ocrState.table[r]) {
        ocrState.table[r] = ocrState.table[r].map(() => '');
      }
      renderOcrTable();
    });
    $('btnAddRow').addEventListener('click', () => {
      const cols = (ocrState.table[0] && ocrState.table[0].length) || 2;
      ocrState.table.push(Array(cols).fill(''));
      renderOcrTable();
    });
    $('btnAddCol').addEventListener('click', () => {
      ocrState.table.forEach((r) => r.push(''));
      renderOcrTable();
    });

    // Export buttons
    $('btnDownloadRecommended').addEventListener('click', () => exportFormat(ocrState.detectedFormat || 'word'));
    $('btnDownloadAll').addEventListener('click', () => {
      ['word', 'excel', 'csv', 'pdf', 'html', 'txt'].forEach((fmt, idx) => {
        setTimeout(() => exportFormat(fmt), idx * 280);
      });
      showToast('Exporting all 6 formats...', 'success');
    });
    document.querySelectorAll('[data-ocr-export]').forEach((btn) => {
      btn.addEventListener('click', () => exportFormat(btn.dataset.ocrExport));
    });

    $('btnCopyOcr').addEventListener('click', async () => {
      const tableActive = $('btnViewTable').classList.contains('active');
      const payload = tableActive
        ? (ocrState.table || []).map((r) => r.join('\t')).join('\n')
        : ($('ocrTextarea').value || '');
      if (!payload.trim()) return showToast('Nothing to copy yet.', 'error');
      try {
        await navigator.clipboard.writeText(payload);
      } catch (_) {
        const ta = document.createElement('textarea');
        ta.value = payload;
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        ta.remove();
      }
      showToast(tableActive ? 'Copied table.' : 'Copied text.', 'success');
    });

    // History filters & actions
    $('libSearch').addEventListener('input', renderHistory);
    $('libTypeFilter').addEventListener('change', renderHistory);
    $('reportList').addEventListener('click', async (e) => {
      const btn = e.target.closest('[data-hist]');
      if (!btn) return;
      const action = btn.dataset.hist;
      const rec = history.find((x) => x.id === btn.dataset.id);
      if (!rec) return;

      if (action === 'open') {
        ocrState.id = rec.id;
        ocrState.imageDataUrl = (rec.photos && rec.photos[0] && rec.photos[0].dataUrl) || '';
        ocrState.imageName = rec.title || 'scan';
        ocrState.detectedFormat = rec.detectedFormat || 'word';
        ocrState.detectedDocType = rec.type || 'Document';
        ocrState.confidence = rec.confidence || 0;
        ocrState.reason = rec.reason || '';
        ocrState.text = rec.text || '';
        ocrState.logos = rec.logos || { left: null, right: null };
        ocrState.table = Array.isArray(rec.table) && rec.table.length ? rec.table : (ocrState.text ? ocrState.text.split(/\n+/).map((ln) => [ln]) : [['']]);

        $('ocrResultCard').style.display = 'block';
        $('ocrSourceImg').src = ocrState.imageDataUrl;
        $('btnReScan').disabled = !ocrState.imageDataUrl;
        $('ocrTitle').value = rec.title || '';
        $('ocrDocType').value = rec.type || '';
        $('ocrTextarea').value = ocrState.text;
        $('ocrDetectedBadge').textContent = `Best match: ${formatLabel(ocrState.detectedFormat)}`;
        $('ocrMetaSummary').textContent = `${ocrState.detectedDocType}${ocrState.confidence ? ` · ${ocrState.confidence}% confidence` : ''}`;
        $('ocrDetectedReason').textContent = ocrState.reason || 'Opened from History.';
        $('btnDownloadRecommended').textContent = `Download ${formatLabel(ocrState.detectedFormat)}`;
        renderOcrTable();
        setOcrView(ocrState.detectedFormat === 'excel' ? 'table' : 'text');
        switchTab('scan');
      } else if (action === 'delete') {
        if (!confirm(`Delete "${rec.title || 'this scan'}"?`)) return;
        await db.deleteReport(rec.id);
        await refreshHistory();
        renderHistory();
        showToast('Deleted.');
      } else {
        exportFormat(action, rec);
      }
    });

    // Settings
    $('btnSaveSettings').addEventListener('click', async () => {
      settings.showWatermark = $('sShowWatermark').checked;
      settings.watermarkText = $('sWatermarkText').value.trim() || 'edzone';
      await db.saveSettings(settings);
      showToast('Settings saved.', 'success');
    });

    $('btnBackupExport').addEventListener('click', async () => {
      const backup = await db.exportBackup();
      const f = exporters.exportBackupJSON(backup);
      showToast(`Saved ${f}`, 'success');
    });
    $('btnBackupImport').addEventListener('click', () => $('inputBackup').click());
    $('inputBackup').addEventListener('change', async (e) => {
      const file = e.target.files && e.target.files[0];
      if (!file) return;
      try {
        const data = JSON.parse(await file.text());
        const count = await db.importBackup(data, { merge: true });
        settings = await db.getSettings();
        applyTheme(settings.theme);
        await refreshHistory();
        renderSettingsForm();
        showToast(`Restored ${count} scan(s).`, 'success');
      } catch (err) {
        showToast('Restore failed: ' + err.message, 'error');
      }
      e.target.value = '';
    });
    $('btnDeleteAllData').addEventListener('click', async () => {
      if (!confirm('Clear all saved scans from this device?')) return;
      await db.clearAllReports();
      await refreshHistory();
      renderHistory();
      showToast('History cleared.');
    });
  }

  async function init() {
    try {
      settings = await db.getSettings();
      applyTheme(settings.theme);
      await refreshHistory();
      renderSettingsForm();
      bindEvents();
      await checkOcrHealth();
      if ('serviceWorker' in navigator && window.location.protocol !== 'file:') {
        navigator.serviceWorker.register('./sw.js').catch(() => {});
      }
    } catch (err) {
      showToast('Init error: ' + err.message, 'error');
    }
  }

  document.addEventListener('DOMContentLoaded', init);
})();
