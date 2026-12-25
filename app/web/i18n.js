"use strict";

(function () {
  const DEFAULT_MANIFEST = [
    { code: "en", name: "English" },
    { code: "it", name: "Italiano" },
  ];

  const STORAGE_KEY = "qwen21_lang";
  const cache = new Map();

  const I18N = {
    manifest: DEFAULT_MANIFEST,
    lang: "en",
    dict: {},
    fallback: {},

    async _fetchJson(url) {
      const res = await fetch(url, { cache: "no-store" });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      return res.json();
    },

    async loadManifest() {
      try {
        const list = await this._fetchJson("/locales/manifest.json");
        if (Array.isArray(list) && list.length) this.manifest = list;
      } catch (_) {
        this.manifest = DEFAULT_MANIFEST;
      }
      return this.manifest;
    },

    hasLang(code) {
      return this.manifest.some((entry) => entry.code === code);
    },

    resolveLang(pref) {
      if (pref && pref !== "auto" && this.hasLang(pref)) return pref;
      try {
        const saved = localStorage.getItem(STORAGE_KEY);
        if (saved && this.hasLang(saved)) return saved;
      } catch (_) {
        // Ignore storage errors in restricted contexts
      }
      const navList = Array.isArray(navigator.languages) && navigator.languages.length
        ? navigator.languages
        : [navigator.language || "en"];
      for (const raw of navList) {
        if (!raw) continue;
        const norm = String(raw).toLowerCase();
        if (this.hasLang(norm)) return norm;
        const primary = norm.split("-")[0];
        if (this.hasLang(primary)) return primary;
      }
      return this.hasLang("en") ? "en" : (this.manifest[0]?.code || "en");
    },

    async loadDict(code) {
      if (cache.has(code)) return cache.get(code);
      try {
        const data = await this._fetchJson(`/locales/${encodeURIComponent(code)}.json`);
        cache.set(code, data || {});
        return cache.get(code);
      } catch (_) {
        return {};
      }
    },

    t(key, vars = {}) {
      let str = this.dict[key] ?? this.fallback[key] ?? key;
      if (vars && typeof vars === "object") {
        str = String(str).replace(/\{(\w+)\}/g, (_, k) =>
          Object.prototype.hasOwnProperty.call(vars, k) && vars[k] !== undefined && vars[k] !== null
            ? String(vars[k])
            : `{${k}}`
        );
      }
      return str;
    },

    applyDOM(root = document) {
      root.querySelectorAll("[data-i18n]").forEach((el) => {
        el.textContent = this.t(el.dataset.i18n);
      });
      root.querySelectorAll("[data-i18n-html]").forEach((el) => {
        el.innerHTML = this.t(el.dataset.i18nHtml);
      });
      root.querySelectorAll("[data-i18n-placeholder]").forEach((el) => {
        el.placeholder = this.t(el.dataset.i18nPlaceholder);
      });
      root.querySelectorAll("[data-i18n-title]").forEach((el) => {
        el.title = this.t(el.dataset.i18nTitle);
      });
      root.querySelectorAll("[data-i18n-aria]").forEach((el) => {
        el.setAttribute("aria-label", this.t(el.dataset.i18nAria));
      });
      document.documentElement.lang = this.lang;
      document.title = this.t("app.title");
    },

    populateSelect(selectEl) {
      if (!selectEl) return;
      selectEl.innerHTML = "";
      for (const item of this.manifest) {
        const opt = document.createElement("option");
        opt.value = item.code;
        opt.textContent = item.name;
        selectEl.appendChild(opt);
      }
      selectEl.value = this.lang;
    },

    async setLanguage(code) {
      const target = this.hasLang(code) ? code : this.resolveLang("auto");
      this.lang = target;
      this.dict = await this.loadDict(target);
      try {
        localStorage.setItem(STORAGE_KEY, target);
      } catch (_) {
        // Ignore storage errors
      }
      this.applyDOM();
      return this.lang;
    },

    async init(pref = "auto") {
      await this.loadManifest();
      this.fallback = await this.loadDict("en");
      const target = this.resolveLang(pref);
      this.lang = target;
      this.dict = target === "en" ? this.fallback : await this.loadDict(target);
      try {
        localStorage.setItem(STORAGE_KEY, target);
      } catch (_) {
        // Ignore storage errors
      }
      this.applyDOM();
      return this.lang;
    },
  };

  window.I18N = I18N;
})();
