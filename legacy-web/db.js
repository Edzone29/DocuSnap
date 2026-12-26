/* DocuSnap IndexedDB Storage Layer (100% Offline) */

const DB_NAME = 'docusnap_db';
const DB_VERSION = 1;

const DEFAULT_DOC_TYPES = [
  'PR',
  'PO',
  'AR',
  'Progress Report',
  'Activity Report',
  'Inspection',
  'Delivery Receipt',
  'General Photos'
];

const DEFAULT_SETTINGS = {
  orgName: '',
  orgSubtitle: 'Photo Documentation & Report',
  logoDataUrl: '',
  paperSize: 'a4',
  layoutPerPage: 2,
  orientation: 'portrait',
  imageQuality: 0.82,
  maxImageDim: 1600,
  watermarkDate: false,
  watermarkCaption: false,
  showWatermark: true,
  watermarkText: 'edzone',
  theme: 'light',
  preparedBy: '',
  preparedRole: 'Prepared by',
  reviewedBy: '',
  reviewedRole: 'Reviewed by',
  approvedBy: '',
  approvedRole: 'Approved by',
  showSignatures: true,
  showHeaders: true,
  showPageNumbers: true,
  docTypes: [...DEFAULT_DOC_TYPES]
};

class DocuDB {
  constructor() {
    this.db = null;
  }

  async open() {
    if (this.db) return this.db;
    return new Promise((resolve, reject) => {
      const req = indexedDB.open(DB_NAME, DB_VERSION);
      req.onupgradeneeded = (e) => {
        const db = e.target.result;
        if (!db.objectStoreNames.contains('reports')) {
          const store = db.createObjectStore('reports', { keyPath: 'id' });
          store.createIndex('updatedAt', 'updatedAt', { unique: false });
          store.createIndex('type', 'type', { unique: false });
        }
        if (!db.objectStoreNames.contains('kv')) {
          db.createObjectStore('kv', { keyPath: 'key' });
        }
      };
      req.onsuccess = (e) => {
        this.db = e.target.result;
        resolve(this.db);
      };
      req.onerror = () => reject(req.error);
    });
  }

  async _tx(storeName, mode, fn) {
    const db = await this.open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(storeName, mode);
      const store = tx.objectStore(storeName);
      let result;
      try {
        result = fn(store);
      } catch (err) {
        reject(err);
        return;
      }
      tx.oncomplete = () => resolve(result && 'result' in result ? result.result : result);
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error || new Error('Transaction aborted'));
    });
  }

  async saveReport(report) {
    const record = {
      ...report,
      updatedAt: Date.now(),
      createdAt: report.createdAt || Date.now()
    };
    await this._tx('reports', 'readwrite', (store) => store.put(record));
    return record;
  }

  async getReport(id) {
    return this._tx('reports', 'readonly', (store) => store.get(id));
  }

  async getAllReports() {
    const items = await this._tx('reports', 'readonly', (store) => store.getAll());
    return (items || []).sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  }

  async deleteReport(id) {
    await this._tx('reports', 'readwrite', (store) => store.delete(id));
  }

  async getKV(key, fallback = null) {
    const rec = await this._tx('kv', 'readonly', (store) => store.get(key));
    return rec ? rec.value : fallback;
  }

  async setKV(key, value) {
    await this._tx('kv', 'readwrite', (store) => store.put({ key, value }));
  }

  async getSettings() {
    const saved = await this.getKV('settings', null);
    if (!saved) return { ...DEFAULT_SETTINGS, docTypes: [...DEFAULT_DOC_TYPES] };
    return {
      ...DEFAULT_SETTINGS,
      ...saved,
      docTypes: Array.isArray(saved.docTypes) && saved.docTypes.length
        ? saved.docTypes
        : [...DEFAULT_DOC_TYPES]
    };
  }

  async saveSettings(settings) {
    await this.setKV('settings', settings);
    return settings;
  }

  async getDraft() {
    return this.getKV('draft', null);
  }

  async saveDraft(draft) {
    await this.setKV('draft', draft);
  }

  async clearDraft() {
    await this._tx('kv', 'readwrite', (store) => store.delete('draft'));
  }

  async clearAllReports() {
    await this._tx('reports', 'readwrite', (store) => store.clear());
  }

  async exportBackup() {
    const reports = await this.getAllReports();
    const settings = await this.getSettings();
    return {
      app: 'DocuSnap',
      version: 1,
      exportedAt: new Date().toISOString(),
      settings,
      reports
    };
  }

  async importBackup(data, { merge = true } = {}) {
    if (!data || !Array.isArray(data.reports)) {
      throw new Error('Invalid backup file format.');
    }
    if (!merge) {
      await this.clearAllReports();
    }
    let count = 0;
    for (const r of data.reports) {
      if (r && r.id && Array.isArray(r.photos)) {
        await this.saveReport(r);
        count++;
      }
    }
    if (data.settings && typeof data.settings === 'object') {
      const current = await this.getSettings();
      await this.saveSettings({
        ...current,
        ...data.settings,
        docTypes: Array.isArray(data.settings.docTypes) && data.settings.docTypes.length
          ? data.settings.docTypes
          : current.docTypes
      });
    }
    return count;
  }
}

window.docuDB = new DocuDB();
window.DOCUSNAP_DEFAULTS = { DEFAULT_DOC_TYPES, DEFAULT_SETTINGS };
