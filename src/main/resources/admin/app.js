// Helmvard Admin: Verhalten aller Seiten. Keine Abhängigkeiten, keine Inline-Skripte (CSP).
(() => {
  "use strict";

  const $ = (sel, root = document) => root.querySelector(sel);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));
  const lang = (document.documentElement.lang || "de").toLowerCase();
  const de = lang === "de";
  const t = (deText, enText) => (de ? deText : enText);
  const locale = de ? "de-DE" : "en-US";

  // ------------------------------------------------------------ Meldungen

  const SVGNS = "http://www.w3.org/2000/svg";
  const ICONS = {
    success: "M20 6 9 17l-5-5",
    error: "M18 6 6 18M6 6l12 12",
    info: "M12 16v-4M12 8h.01",
  };
  function icon(path, cls) {
    const svg = document.createElementNS(SVGNS, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    svg.setAttribute("class", cls);
    const p = document.createElementNS(SVGNS, "path");
    p.setAttribute("d", path);
    svg.appendChild(p);
    return svg;
  }

  const toastBox = $("#toasts");
  /** Meldung mit Titel; bleibt bei Fehlern länger stehen und pausiert, solange die Maus darüber ist. */
  function toast(msg, type = "info", title) {
    if (!toastBox || !msg) return;
    if (!ICONS[type]) type = "info";
    const el = document.createElement("div");
    el.className = "toast toast-" + type;
    el.setAttribute("role", type === "error" ? "alert" : "status");
    const body = document.createElement("div");
    body.className = "toast-body";
    const head = document.createElement("strong");
    head.textContent = title || { success: t("Erledigt", "Done"), error: t("Das hat nicht geklappt", "That did not work"), info: t("Hinweis", "Note") }[type];
    const text = document.createElement("span");
    text.textContent = msg;
    body.append(head, text);
    const close = document.createElement("button");
    close.type = "button";
    close.className = "toast-close";
    close.setAttribute("aria-label", t("Schließen", "Close"));
    close.appendChild(icon(ICONS.error, "i"));
    const bar = document.createElement("span");
    bar.className = "toast-bar";
    el.append(icon(ICONS[type], "toast-icon"), body, close, bar);
    toastBox.appendChild(el);

    const life = type === "error" ? 7000 : 4000;
    bar.style.animationDuration = life + "ms";
    let left = life, started = Date.now(), timer;
    const remove = () => {
      el.classList.remove("in");
      el.classList.add("out");
      setTimeout(() => el.remove(), 260);
    };
    const run = () => {
      started = Date.now();
      timer = setTimeout(remove, left);
    };
    el.addEventListener("mouseenter", () => {
      clearTimeout(timer);
      left -= Date.now() - started;
      el.classList.add("paused");
    });
    el.addEventListener("mouseleave", () => {
      el.classList.remove("paused");
      run();
    });
    close.addEventListener("click", () => {
      clearTimeout(timer);
      remove();
    });
    requestAnimationFrame(() => el.classList.add("in"));
    run();
  }
  window.hvToast = toast;

  // ------------------------------------------------------------ Bestätigungsdialog

  /** Eigener Dialog statt confirm(): mit Titel, Gefahr-Hervorhebung und Tastatur (Esc bricht ab). */
  function ask(message, { danger = false, confirmLabel } = {}) {
    return new Promise((resolve) => {
      const dlg = document.createElement("dialog");
      dlg.className = "modal" + (danger ? " modal-danger" : "");
      const h = document.createElement("h2");
      h.textContent = danger ? t("Bist du sicher?", "Are you sure?") : t("Bitte bestätigen", "Please confirm");
      const p = document.createElement("p");
      p.textContent = message;
      const row = document.createElement("div");
      row.className = "modal-actions";
      const cancel = document.createElement("button");
      cancel.type = "button";
      cancel.className = "btn";
      cancel.textContent = t("Abbrechen", "Cancel");
      const ok = document.createElement("button");
      ok.type = "button";
      ok.className = "btn " + (danger ? "btn-danger-solid" : "btn-primary");
      ok.textContent = confirmLabel || t("Fortfahren", "Continue");
      row.append(cancel, ok);
      dlg.append(icon(danger ? "M12 9v4M12 17h.01M10.3 3.9 1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z" : ICONS.info, "modal-icon"), h, p, row);
      document.body.appendChild(dlg);
      const done = (v) => {
        dlg.classList.add("closing");
        setTimeout(() => {
          dlg.close();
          dlg.remove();
        }, 160);
        resolve(v);
      };
      cancel.addEventListener("click", () => done(false));
      ok.addEventListener("click", () => done(true));
      dlg.addEventListener("cancel", (ev) => {
        ev.preventDefault();
        done(false);
      });
      dlg.showModal();
      (danger ? cancel : ok).focus();
    });
  }
  window.hvAsk = ask;

  (function toastFromUrl() {
    const url = new URL(location.href);
    const msg = url.searchParams.get("toast");
    if (!msg) return;
    toast(msg, url.searchParams.get("toastType") || "info");
    url.searchParams.delete("toast");
    url.searchParams.delete("toastType");
    history.replaceState(null, "", url.pathname + (url.search || "") + url.hash);
  })();

  // ------------------------------------------------------------ Cookie-Hinweis

  const cookieNote = $("[data-cookie-note]");
  if (cookieNote && !document.cookie.split(";").some((c) => c.trim().startsWith("hv_cookie_consent="))) {
    const back = $("[data-cookie-back]", cookieNote);
    if (back) back.value = location.pathname + location.search;
    cookieNote.hidden = false;
  }

  // ------------------------------------------------------------ Zeiten

  const absFmt = new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeStyle: "short" });
  const relFmt = new Intl.RelativeTimeFormat(locale, { numeric: "auto" });

  function relative(date) {
    const sec = (date.getTime() - Date.now()) / 1000;
    const abs = Math.abs(sec);
    if (abs < 45) return t("gerade eben", "just now");
    if (abs < 3600) return relFmt.format(Math.round(sec / 60), "minute");
    if (abs < 86400) return relFmt.format(Math.round(sec / 3600), "hour");
    if (abs < 86400 * 30) return relFmt.format(Math.round(sec / 86400), "day");
    return absFmt.format(date);
  }

  function formatTimes(root = document) {
    $$("time[datetime]", root).forEach((el) => {
      const d = new Date(el.getAttribute("datetime"));
      if (Number.isNaN(d.getTime())) return;
      el.textContent = el.hasAttribute("data-rel") ? relative(d) : absFmt.format(d);
      el.title = absFmt.format(d);
    });
  }
  formatTimes();
  setInterval(() => $$("time[data-rel]").length && formatTimes(), 30000);

  // ------------------------------------------------------------ Tabellen

  const numFmt = new Intl.NumberFormat(locale);

  function sortValue(td) {
    if (!td) return "";
    const raw = td.dataset.sort ?? td.textContent.trim();
    if (raw !== "" && !Number.isNaN(Number(raw))) return Number(raw);
    return raw.toLowerCase();
  }

  function initTable(card) {
    const table = $("table", card);
    const tbody = $("tbody", table);
    const search = $("[data-table-search]", card);
    const count = $("[data-table-count]", card);
    const csv = $("[data-table-csv]", card);
    const headers = $$("thead th", table);

    const rows = () => $$("tr:not(.empty-row)", tbody);

    function refresh() {
      const q = (search?.value || "").trim().toLowerCase();
      let visible = 0;
      rows().forEach((tr) => {
        const show = !q || tr.textContent.toLowerCase().includes(q);
        tr.hidden = !show;
        if (show) visible++;
      });
      const total = rows().length;
      $(".empty-row", tbody)?.remove();
      if (visible === 0) {
        const tr = document.createElement("tr");
        tr.className = "empty-row";
        const td = document.createElement("td");
        td.colSpan = headers.length || 1;
        td.className = "muted";
        td.textContent = total === 0 ? tbody.dataset.empty || "–" : t("Keine Treffer", "No matches");
        tr.appendChild(td);
        tbody.appendChild(tr);
      }
      if (count) count.textContent = q ? t(`${visible} von ${total}`, `${visible} of ${total}`) : numFmt.format(total);
    }

    headers.forEach((th, idx) => {
      const btn = $(".sort", th);
      if (!btn) return;
      btn.addEventListener("click", () => {
        const asc = th.getAttribute("aria-sort") !== "ascending";
        headers.forEach((h) => h.removeAttribute("aria-sort"));
        th.setAttribute("aria-sort", asc ? "ascending" : "descending");
        const sorted = rows().sort((a, b) => {
          const av = sortValue(a.children[idx]);
          const bv = sortValue(b.children[idx]);
          return (av < bv ? -1 : av > bv ? 1 : 0) * (asc ? 1 : -1);
        });
        tbody.append(...sorted);
      });
    });

    search?.addEventListener("input", refresh);

    csv?.addEventListener("click", () => {
      const lines = [headers.map((h) => h.textContent.trim())]
        .concat(rows().filter((r) => !r.hidden).map((r) => Array.from(r.children).map((td) => td.textContent.trim().replace(/\s+/g, " "))))
        .map((cells) => cells.map((c) => '"' + c.replace(/"/g, '""') + '"').join(","));
      const blob = new Blob(["﻿" + lines.join("\n")], { type: "text/csv;charset=utf-8" });
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = csv.dataset.tableCsv + ".csv";
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 1000);
    });

    card._refresh = refresh;
    refresh();
  }
  $$("[data-table]").forEach(initTable);

  // ------------------------------------------------------------ Live-Aktualisierung

  function applyStats(json) {
    $$("[data-stat]").forEach((el) => {
      const v = json[el.dataset.stat];
      if (typeof v === "number") el.textContent = numFmt.format(v);
    });
    // Vom Server gerenderte Bausteine, z. B. die Verteilung nach Server
    for (const key in json.html || {}) {
      const el = $(`[data-live-html="${key}"]`);
      if (el) el.innerHTML = json.html[key];
    }
  }

  async function reloadLive(target) {
    const tbody = $(`[data-live="${target}"]`);
    if (!tbody) return;
    const url = tbody.dataset.liveUrl + (target === "audit" ? location.search : "");
    const r = await fetch(url, { headers: { Accept: "application/json" } });
    if (!r.ok) return;
    const json = await r.json();
    tbody.innerHTML = json.rowsHtml || "";
    formatTimes(tbody);
    const card = tbody.closest("[data-table]");
    if (card?._refresh) card._refresh();
    applyStats(json);
  }

  const liveStatus = $("[data-live-status]");
  const liveHandlers = [];

  function setLive(on) {
    if (!liveStatus) return;
    liveStatus.classList.toggle("is-on", on);
    liveStatus.classList.toggle("is-off", !on);
    $("[data-live-label]", liveStatus).textContent = on ? "Live" : t("Getrennt, verbinde neu", "Disconnected, retrying");
  }

  function connectLive() {
    if (!liveStatus || !window.EventSource) return;
    const es = new EventSource("/admin/api/live/stream");
    es.addEventListener("open", () => setLive(true));
    es.addEventListener("error", () => setLive(false));
    es.addEventListener("invalidate", (ev) => {
      let targets = [];
      try {
        targets = JSON.parse(ev.data).targets || [];
      } catch (e) {
        return;
      }
      targets.forEach((tg) => reloadLive(tg).catch(() => {}));
      liveHandlers.forEach((h) => h(targets));
      document.dispatchEvent(new CustomEvent("hv:live", { detail: targets }));
    });
  }
  connectLive();

  // ------------------------------------------------------------ Reiter und Tastatur

  document.documentElement.classList.add("js");
  $$("[data-tabs]").forEach((box) => {
    const tabs = $$("[role=tab]", box);
    const show = (tab, focus) => {
      tabs.forEach((t) => {
        const on = t === tab;
        t.classList.toggle("on", on);
        t.setAttribute("aria-selected", String(on));
        t.tabIndex = on ? 0 : -1;
        $("#" + t.getAttribute("aria-controls")).hidden = !on;
      });
      if (focus) tab.focus();
    };
    tabs.forEach((t, i) => {
      t.addEventListener("click", () => show(t));
      t.addEventListener("keydown", (ev) => {
        const step = ev.key === "ArrowRight" ? 1 : ev.key === "ArrowLeft" ? -1 : 0;
        if (step) show(tabs[(i + step + tabs.length) % tabs.length], true);
      });
    });
    if (tabs.length) show(tabs[0]);
  });

  // "/" springt in die Tabellensuche
  document.addEventListener("keydown", (ev) => {
    if (ev.key !== "/" || ev.ctrlKey || ev.metaKey || ev.altKey) return;
    const t = ev.target;
    if (t.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName)) return;
    const search = $("[data-table-search]");
    if (!search) return;
    ev.preventDefault();
    search.focus();
  });

  // ------------------------------------------------------------ Kleine Helfer

  document.addEventListener("click", async (ev) => {
    const copy = ev.target.closest("[data-copy]");
    if (copy) {
      try {
        await navigator.clipboard.writeText(copy.dataset.copy);
        toast(t("Kopiert", "Copied"), "success");
      } catch (e) {
        toast(t("Kopieren nicht möglich", "Copy failed"), "error");
      }
      return;
    }
    const chip = ev.target.closest("[data-hours]");
    if (chip) {
      const form = chip.closest("form");
      const input = $("[data-hours-input]", form);
      if (input) input.value = chip.dataset.hours;
      $$("[data-hours]", form).forEach((c) => c.classList.toggle("on", c === chip));
    }
  });

  document.addEventListener("input", (ev) => {
    if (!ev.target.matches("[data-hours-input]")) return;
    const form = ev.target.closest("form");
    $$("[data-hours]", form).forEach((c) => c.classList.toggle("on", c.dataset.hours === ev.target.value));
  });

  document.addEventListener("submit", (ev) => {
    // Formulare, die ein Skript selbst abschickt (z. B. Chat), nicht sperren
    if (ev.defaultPrevented) return;
    const form = ev.target;
    const question = ev.submitter?.dataset.confirmButton || form.dataset.confirm;
    if (question && form.dataset.confirmed !== "1") {
      ev.preventDefault();
      const submitter = ev.submitter;
      ask(question, { danger: form.hasAttribute("data-confirm-danger") || !!submitter?.classList.contains("btn-danger") }).then((yes) => {
        if (!yes) return;
        form.dataset.confirmed = "1";
        form.requestSubmit(submitter || undefined);
      });
      return;
    }
    // Ortszeit des Browsers als ISO mitschicken, damit der Server die richtige Zeitzone kennt
    const local = $("[data-local-time-input]", form);
    const iso = $("[data-local-time-iso]", form);
    if (local && iso && local.value) iso.value = new Date(local.value).toISOString();
    // Doppelklicks verhindern
    $$("button[type=submit]", form).forEach((b) => setTimeout(() => (b.disabled = true), 0));
  });

  $$("form[data-autosubmit] select").forEach((s) => s.addEventListener("change", () => s.form.submit()));

  // Bann mit Vorlage: Dauer kommt aus der Vorlage, Grund wird optional
  $$("[data-template-select]").forEach((sel) => {
    const form = sel.closest("form");
    const sync = () => {
      const manual = $("[data-manual-duration]", form);
      const reason = $("[data-reason-input]", form);
      if (manual) manual.hidden = !!sel.value;
      if (reason) reason.required = !sel.value;
    };
    sel.addEventListener("change", sync);
    sync();
  });

  // Rechte-Matrix: speichert jede Änderung sofort
  document.addEventListener("change", async (ev) => {
    const cb = ev.target;
    if (!cb.matches?.("input[data-role-id][data-perm-key]")) return;
    cb.disabled = true;
    try {
      const body = new URLSearchParams({ roleId: cb.dataset.roleId, permKey: cb.dataset.permKey, enabled: cb.checked ? "1" : "0" });
      const r = await fetch("/admin/roles/perms/set", { method: "POST", body });
      if (!r.ok) throw new Error(String(r.status));
      toast(t("Gespeichert", "Saved"), "success");
    } catch (e) {
      cb.checked = !cb.checked;
      toast(t("Speichern fehlgeschlagen", "Save failed"), "error");
    } finally {
      cb.disabled = false;
    }
  });

  // ------------------------------------------------------------ Setup-Assistent

  const wiz = $("[data-wizard]");
  if (wiz) {
    const steps = $$("[data-step]", wiz);
    const prog = $$("[data-wizard-progress] li", wiz);
    const back = $("[data-wizard-back]", wiz), next = $("[data-wizard-next]", wiz);
    const fin = $("[data-wizard-finish]", wiz), count = $("[data-wizard-count]", wiz);
    let i = 0;
    wiz.classList.add("is-stepped");
    const show = () => {
      steps.forEach((st, k) => (st.hidden = k !== i));
      prog.forEach((p, k) => {
        p.classList.toggle("on", k === i);
        p.classList.toggle("done", k < i);
      });
      back.hidden = i === 0;
      next.hidden = i === steps.length - 1;
      fin.hidden = i !== steps.length - 1;
      count.textContent = `${i + 1} / ${steps.length}`;
      $$("[data-summary-out]", wiz).forEach((o) => {
        const src = $(`[data-summary="${o.dataset.summaryOut}"]`, wiz);
        o.textContent = src && src.value.trim() ? src.value.trim() : t("später", "later");
      });
      $("input:not([type=hidden])", steps[i])?.focus();
    };
    // Prüft nur den sichtbaren Schritt; Passwort-Wiederholung und "Pflicht, wenn Benutzername gesetzt"
    const valid = () => {
      for (const inp of $$("input", steps[i])) {
        const w = inp.dataset.requiredWith;
        if (w) inp.required = !!$(`[name="${w}"]`, wiz).value.trim();
        const m = inp.dataset.match;
        inp.setCustomValidity(m && inp.value !== $(`[name="${m}"]`, wiz).value ? t("Stimmt nicht überein", "Does not match") : "");
        if (!inp.checkValidity()) {
          inp.reportValidity();
          return false;
        }
      }
      return true;
    };
    next.addEventListener("click", () => {
      if (!valid()) return;
      i++;
      show();
    });
    back.addEventListener("click", () => {
      i--;
      show();
    });
    wiz.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter" && ev.target.tagName === "INPUT" && i < steps.length - 1) {
        ev.preventDefault();
        next.click();
      }
    });
    wiz.addEventListener("submit", (ev) => {
      for (let k = 0; k < steps.length; k++) {
        i = k;
        if (!valid()) {
          ev.preventDefault();
          show();
          return;
        }
      }
    });
    show();
  }

  // ------------------------------------------------------------ Profilbild

  $$("[data-avatar-input]").forEach((input) => {
    input.addEventListener("change", async () => {
      const file = input.files?.[0];
      if (!file) return;
      if (file.size > 5 * 1024 * 1024) {
        toast(t("Das Bild ist größer als 5 MB", "The picture is larger than 5 MB"), "error");
        return;
      }
      const label = input.closest("label");
      label?.classList.add("is-busy");
      try {
        const r = await fetch("/admin/account/avatar", { method: "POST", body: file, headers: { "Content-Type": file.type || "application/octet-stream" } });
        if (!r.ok) {
          const j = await r.json().catch(() => ({}));
          throw new Error(j.details || t("Hochladen fehlgeschlagen", "Upload failed"));
        }
        location.href = "/admin/account?toastType=success&toast=" + encodeURIComponent(t("Profilbild gespeichert", "Picture saved"));
      } catch (e) {
        toast(e.message, "error");
      } finally {
        label?.classList.remove("is-busy");
        input.value = "";
      }
    });
  });

  // ------------------------------------------------------------ Präfix-Vorschau (Minecraft-Farbcodes)

  function renderMc(target, text, tail) {
    target.replaceChildren();
    const wrap = document.createElement("span");
    wrap.className = "mc";
    let color = "f", styles = "", run = "";
    const flush = () => {
      if (!run) return;
      const sp = document.createElement("span");
      sp.className = "mc-" + color + [...styles].map((c) => " mc-" + c).join("");
      sp.textContent = run;
      wrap.appendChild(sp);
      run = "";
    };
    for (let i = 0; i < text.length; i++) {
      const ch = text[i];
      const code = (text[i + 1] || "").toLowerCase();
      if ((ch === "§" || ch === "&") && "0123456789abcdefklmnor".includes(code) && code) {
        flush();
        if ("0123456789abcdef".includes(code)) {
          color = code;
          styles = "";
        } else if (code === "r") {
          color = "f";
          styles = "";
        } else if (code !== "k" && !styles.includes(code)) styles += code;
        i++;
        continue;
      }
      run += ch;
    }
    flush();
    target.append(wrap, tail);
  }
  $$("[data-prefix-input]").forEach((input) => {
    const preview = $("[data-prefix-preview]");
    if (!preview) return;
    const tail = preview.lastElementChild.cloneNode(true);
    input.addEventListener("input", () => renderMc(preview, input.value, tail.cloneNode(true)));
  });

  // ------------------------------------------------------------ Einführung beim ersten Login

  if (document.body.classList.contains("show-tour")) {
    const has = (href) => !!$(`.nav a[href="${href}"]`);
    const steps = [
      { title: t("Willkommen im Team", "Welcome to the team"), text: t(
          "Helmvard ist eure Leitstelle: Spieler, Bans, Server und Team an einem Ort. In vier kurzen Schritten zeigen wir dir das Wichtigste.",
          "Helmvard is your control room: players, bans, servers and team in one place. Four short steps show you the essentials.") },
      has("/admin/players") && { title: t("Spieler", "Players"), sel: '.nav a[href="/admin/players"]', text: t(
          "Hier findest du jeden Spieler. Auf seiner Seite verwarnst, mutest, kickst oder bannst du ihn, siehst Zweitaccounts und sein Risiko.",
          "Find every player here. On their page you warn, mute, kick or ban them and see alt accounts and their risk.") },
      has("/admin/analytics") && { title: t("Analysen", "Analytics"), sel: '.nav a[href="/admin/analytics"]', text: t(
          "Wann wird gespielt, was ist beliebt, wer bleibt weg? Die Analysen beantworten das mit echten Zahlen.",
          "When do people play, what is popular, who stopped coming? Analytics answers that with real numbers.") },
      has("/admin/chat") && { title: t("Teamchat", "Team chat"), sel: '.nav a[href="/admin/chat"]', text: t(
          "Kanäle und Privatnachrichten, Ende-zu-Ende-verschlüsselt. Nicht einmal der Server kann mitlesen.",
          "Channels and direct messages, end-to-end encrypted. Not even the server can read them.") },
      { title: t("Dein Profil", "Your profile"), sel: ".me-link", text: t(
          "Lade ein Profilbild hoch und schreib ein paar Worte über dich. So erkennt dich das Team sofort.",
          "Upload a picture and write a few words about yourself. That way the team recognises you right away.") },
    ].filter(Boolean);

    let i = 0;
    const dlg = document.createElement("dialog");
    dlg.className = "modal tour";
    document.body.appendChild(dlg);
    const finish = () => {
      $$(".tour-spot").forEach((e) => e.classList.remove("tour-spot"));
      dlg.classList.add("closing");
      setTimeout(() => dlg.remove(), 160);
      fetch("/admin/onboarded", { method: "POST" }).catch(() => {});
    };
    const render = () => {
      const s = steps[i];
      $$(".tour-spot").forEach((e) => e.classList.remove("tour-spot"));
      if (s.sel) $(s.sel)?.classList.add("tour-spot");
      dlg.replaceChildren();
      const dots = document.createElement("div");
      dots.className = "tour-dots";
      steps.forEach((_, k) => {
        const d = document.createElement("span");
        if (k === i) d.className = "on";
        dots.appendChild(d);
      });
      const h = document.createElement("h2");
      h.textContent = s.title;
      const p = document.createElement("p");
      p.textContent = s.text;
      const row = document.createElement("div");
      row.className = "modal-actions";
      const skip = document.createElement("button");
      skip.type = "button";
      skip.className = "btn btn-ghost";
      skip.textContent = t("Überspringen", "Skip");
      skip.addEventListener("click", () => { dlg.close(); finish(); });
      const next = document.createElement("button");
      next.type = "button";
      next.className = "btn btn-primary";
      next.textContent = i === steps.length - 1 ? t("Los geht's", "Let's go") : t("Weiter", "Next");
      next.addEventListener("click", () => {
        if (i === steps.length - 1) {
          dlg.close();
          finish();
          return;
        }
        i++;
        dlg.classList.remove("step");
        void dlg.offsetWidth; // Animation pro Schritt neu starten
        dlg.classList.add("step");
        render();
      });
      row.append(skip, next);
      dlg.append(dots, h, p, row);
      next.focus();
    };
    dlg.addEventListener("cancel", (ev) => {
      ev.preventDefault();
      dlg.close();
      finish();
    });
    render();
    dlg.showModal();
  }

  // ------------------------------------------------------------ Server-Statistik

  const statsRoot = $("[data-stats-root]");
  if (statsRoot) initStats(statsRoot);

  function initStats(root) {
    const serverKey = root.dataset.serverKey;
    const fixed1 = new Intl.NumberFormat(locale, { minimumFractionDigits: 1, maximumFractionDigits: 1 });
    const timeFmt = new Intl.DateTimeFormat(locale, { hour: "2-digit", minute: "2-digit" });
    const fullFmt = new Intl.DateTimeFormat(locale, { dateStyle: "short", timeStyle: "medium" });
    const set = (key, text) => $$(`[data-m="${key}"]`).forEach((el) => (el.textContent = text));
    const bar = (key, frac) => {
      const el = $(`[data-bar="${key}"]`);
      if (!el) return;
      el.style.setProperty("--pct", Math.round(Math.max(0, Math.min(1, frac)) * 100) + "%");
      el.classList.toggle("hot", frac >= 0.9);
    };

    function applyLatest(m) {
      $("[data-no-metrics]").hidden = !!m;
      if (!m) return;
      set("playersOnline", m.playersOnline == null ? "–" : numFmt.format(m.playersOnline));
      set("playersMax", m.playersMax == null ? "–" : numFmt.format(m.playersMax));
      set("tps", m.tps == null ? "–" : fixed1.format(m.tps));
      if (m.cpuLoad != null) {
        set("cpu", Math.round(m.cpuLoad * 100) + " %");
        bar("cpu", m.cpuLoad);
      }
      // RAM-Diagramm reicht bis zum Maximum des Servers, so liest man die Auslastung direkt ab
      series.ram.ceil = m.ramMaxMb ? m.ramMaxMb / 1024 : null;
      if (m.ramUsedMb != null && m.ramMaxMb) {
        const frac = m.ramUsedMb / m.ramMaxMb;
        set("ram", Math.round(frac * 100) + " %");
        set("ramDetail", `${fixed1.format(m.ramUsedMb / 1024)} / ${fixed1.format(m.ramMaxMb / 1024)} GB`);
        bar("ram", frac);
      }
      set("rx", m.rxKbps == null ? "–" : numFmt.format(Math.round(m.rxKbps)));
      set("tx", m.txKbps == null ? "–" : numFmt.format(Math.round(m.txKbps)));
      set("updated", fullFmt.format(new Date(m.updatedAtIso)));
    }

    const SVG = "http://www.w3.org/2000/svg";
    const node = (name, attrs, parent) => {
      const el = document.createElementNS(SVG, name);
      for (const k in attrs) el.setAttribute(k, attrs[k]);
      if (parent) parent.appendChild(el);
      return el;
    };

    const series = {
      players: { get: (p) => p.playersOnline, fmt: (v) => numFmt.format(Math.round(v)), floor: 0 },
      tps: { get: (p) => p.tps, fmt: (v) => fixed1.format(v), floor: 0, ceil: 20 },
      cpu: { get: (p) => (p.cpuLoad == null ? null : p.cpuLoad * 100), fmt: (v) => Math.round(v) + " %", floor: 0, ceil: 100 },
      ram: { get: (p) => (p.ramUsedMb == null ? null : p.ramUsedMb / 1024), fmt: (v) => fixed1.format(v) + " GB", floor: 0, ceil: null },
    };

    // Obergrenze, die sich in vier glatte Schritte teilen lässt (z. B. 0, 25, 50, 75, 100)
    function niceMax(v) {
      if (v <= 0) return 1;
      const raw = v / 4;
      const pow = Math.pow(10, Math.floor(Math.log10(raw)));
      for (const m of [1, 1.5, 2, 2.5, 5, 10]) if (m * pow >= raw) return m * pow * 4;
      return 40 * pow;
    }

    function draw(svg, key, points) {
      const s = series[key];
      const readout = $(`[data-readout="${key}"]`);
      const data = points
        .map((p) => ({ t: Date.parse(p.atIso), v: s.get(p) }))
        .filter((d) => Number.isFinite(d.t) && d.v != null && Number.isFinite(d.v));

      svg.replaceChildren();
      const w = svg.clientWidth || 600;
      const h = svg.clientHeight || 200;
      svg.setAttribute("viewBox", `0 0 ${w} ${h}`);

      if (data.length < 2) {
        node("text", { x: 0, y: 16, class: "nodata" }, svg).textContent = t("Noch zu wenige Messwerte", "Not enough data yet");
        if (readout) readout.textContent = "";
        return;
      }

      const padL = 44, padR = 8, padT = 8, padB = 24;
      const maxV = s.ceil || niceMax(Math.max(...data.map((d) => d.v)) * 1.1);
      const minV = s.floor ?? 0;
      const t0 = data[0].t, t1 = data[data.length - 1].t;
      const x = (tm) => padL + ((tm - t0) / (t1 - t0 || 1)) * (w - padL - padR);
      const y = (v) => padT + (1 - (v - minV) / (maxV - minV || 1)) * (h - padT - padB);

      const ticks = 4;
      for (let i = 0; i <= ticks; i++) {
        const v = minV + ((maxV - minV) * i) / ticks;
        node("line", { x1: padL, x2: w - padR, y1: y(v), y2: y(v), class: "grid" }, svg);
        node("text", { x: padL - 8, y: y(v) + 4, "text-anchor": "end", class: "axis" }, svg).textContent = s.fmt(v);
      }
      node("text", { x: padL, y: h - 4, class: "axis" }, svg).textContent = timeFmt.format(new Date(t0));
      node("text", { x: w - padR, y: h - 4, "text-anchor": "end", class: "axis" }, svg).textContent = timeFmt.format(new Date(t1));

      const path = data.map((d, i) => (i ? "L" : "M") + x(d.t).toFixed(1) + " " + y(d.v).toFixed(1)).join(" ");
      node("path", { d: `${path} L${x(t1).toFixed(1)} ${y(minV)} L${x(t0).toFixed(1)} ${y(minV)} Z`, class: "area" }, svg);
      node("path", { d: path, class: "line" }, svg);

      const cursor = node("line", { y1: padT, y2: h - padB, class: "cursor", visibility: "hidden" }, svg);
      const dot = node("circle", { r: 4, class: "cursor-dot", visibility: "hidden" }, svg);
      const last = data[data.length - 1];
      const show = (d) => {
        if (readout) readout.textContent = `${s.fmt(d.v)} · ${timeFmt.format(new Date(d.t))}`;
      };
      show(last);

      svg.onpointermove = (ev) => {
        const rect = svg.getBoundingClientRect();
        const px = ((ev.clientX - rect.left) / rect.width) * w;
        let best = data[0];
        for (const d of data) if (Math.abs(x(d.t) - px) < Math.abs(x(best.t) - px)) best = d;
        cursor.setAttribute("x1", x(best.t));
        cursor.setAttribute("x2", x(best.t));
        dot.setAttribute("cx", x(best.t));
        dot.setAttribute("cy", y(best.v));
        cursor.setAttribute("visibility", "visible");
        dot.setAttribute("visibility", "visible");
        show(best);
      };
      svg.onpointerleave = () => {
        cursor.setAttribute("visibility", "hidden");
        dot.setAttribute("visibility", "hidden");
        show(last);
      };
    }

    let lastPoints = [];
    function drawAll() {
      $$("[data-chart]", root).forEach((svg) => draw(svg, svg.dataset.chart, lastPoints));
    }

    async function refresh() {
      const r = await fetch(`/admin/api/live/stats/history?serverKey=${encodeURIComponent(serverKey)}&limit=600`, {
        headers: { Accept: "application/json" },
      });
      if (!r.ok) return;
      const json = await r.json();
      applyLatest(json.latest);
      lastPoints = Array.isArray(json.points) ? json.points : [];
      drawAll();
    }

    try {
      applyLatest(JSON.parse($("#stats-seed").textContent).latest);
    } catch (e) {
      /* Seed fehlt: refresh() holt alles */
    }
    refresh().catch(() => {});

    let resizeTimer;
    window.addEventListener("resize", () => {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(drawAll, 120);
    });

    // Live per SSE; fällt sie aus, alle 10 s nachladen
    let pending = false;
    liveHandlers.push((targets) => {
      if (!targets.includes("stats") || pending) return;
      pending = true;
      setTimeout(() => {
        pending = false;
        refresh().catch(() => {});
      }, 500);
    });
    setInterval(() => {
      if (!liveStatus?.classList.contains("is-on")) refresh().catch(() => {});
    }, 10000);
  }
})();
