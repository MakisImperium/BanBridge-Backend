// Helmvard Teamchat: Ende-zu-Ende-Verschlüsselung im Browser (WebCrypto) und Oberfläche.
//
// Schlüssel:
//  - Jede Person hat ein ECDH-P-256-Schlüsselpaar. Der private Schlüssel liegt auf dem Server nur verschlüsselt
//    (AES-256-GCM, Schlüssel aus der Chat-Passphrase per PBKDF2-SHA-256, 600 000 Runden). Auf diesem Gerät liegt er
//    als nicht exportierbarer CryptoKey in IndexedDB.
//  - Jeder Chat hat je Version einen AES-256-GCM-Schlüssel. Er wird für jedes Mitglied verpackt:
//    ECDH(eigener privater, öffentlicher des Mitglieds) -> HKDF-SHA-256 -> AES-GCM.
//  - Nachrichten: AES-GCM mit Kanalschlüssel; Kanal, Version und Absender sind als AAD gebunden.
// Der Server sieht nur öffentliche Schlüssel, verpackte Schlüssel und Chiffretexte.
(() => {
  "use strict";

  const root = document.querySelector("[data-chat]");
  if (!root || !window.crypto?.subtle) {
    if (root) root.textContent = "WebCrypto fehlt: Der Chat braucht HTTPS (oder localhost).";
    return;
  }

  const $ = (sel, r = document) => r.querySelector(sel);
  const de = (document.documentElement.lang || "de").startsWith("de");
  const t = (a, b) => (de ? a : b);
  const locale = de ? "de-DE" : "en-US";
  const toast = (m, type, title) => window.hvToast?.(m, type, title);
  const ask = (m, o) => (window.hvAsk ? window.hvAsk(m, o) : Promise.resolve(confirm(m)));
  const subtle = crypto.subtle;
  const enc = new TextEncoder();
  const dec = new TextDecoder();
  const ME = root.dataset.me;
  const KDF_ITERATIONS = 600000;

  // ------------------------------------------------------------ Hilfen

  const b64 = (buf) => {
    const bytes = new Uint8Array(buf);
    let s = "";
    for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
    return btoa(s);
  };
  const unb64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
  const rand = (n) => crypto.getRandomValues(new Uint8Array(n));

  async function api(path, body) {
    const opts = body === undefined ? { headers: { Accept: "application/json" } }
      : { method: "POST", headers: { "Content-Type": "application/json", Accept: "application/json" }, body: JSON.stringify(body) };
    const r = await fetch(path, opts);
    const j = await r.json().catch(() => ({}));
    if (!r.ok) {
      const e = new Error(j.details || t("Anfrage fehlgeschlagen", "Request failed"));
      e.status = r.status;
      throw e;
    }
    return j;
  }

  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }

  // ------------------------------------------------------------ Schlüsselspeicher (IndexedDB, nur dieses Gerät)

  const idb = new Promise((resolve, reject) => {
    const r = indexedDB.open("helmvard-chat", 1);
    r.onupgradeneeded = () => r.result.createObjectStore("keys");
    r.onsuccess = () => resolve(r.result);
    r.onerror = () => reject(r.error);
  });
  async function store(op, key, value) {
    const db = await idb;
    return new Promise((resolve, reject) => {
      const tx = db.transaction("keys", op === "get" ? "readonly" : "readwrite");
      const os = tx.objectStore("keys");
      const req = op === "get" ? os.get(key) : op === "put" ? os.put(value, key) : os.delete(key);
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  // ------------------------------------------------------------ Kryptografie

  const ECDH = { name: "ECDH", namedCurve: "P-256" };

  async function passKey(passphrase, salt, iterations) {
    const base = await subtle.importKey("raw", enc.encode(passphrase), "PBKDF2", false, ["deriveKey"]);
    return subtle.deriveKey({ name: "PBKDF2", hash: "SHA-256", salt, iterations }, base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
  }

  /** Neues Schlüsselpaar; der private Schlüssel geht nur mit der Passphrase verschlüsselt zum Server. */
  async function createIdentity(passphrase) {
    const pair = await subtle.generateKey(ECDH, true, ["deriveBits"]);
    const spki = await subtle.exportKey("spki", pair.publicKey);
    const pkcs8 = await subtle.exportKey("pkcs8", pair.privateKey);
    const salt = rand(16), iv = rand(12);
    const wrapped = await subtle.encrypt({ name: "AES-GCM", iv }, await passKey(passphrase, salt, KDF_ITERATIONS), pkcs8);
    const pub = b64(spki);
    await api("/admin/api/chat/identity", { publicKey: pub, wrappedPrivate: b64(wrapped), iv: b64(iv), salt: b64(salt), iterations: KDF_ITERATIONS });
    const priv = await subtle.importKey("pkcs8", pkcs8, ECDH, false, ["deriveBits"]);
    // bereits entschlüsselte Kanalschlüssel bleiben: sie hängen nicht am persönlichen Schlüssel
    await store("put", "id:" + ME, { priv, pub });
    return { priv, pub };
  }

  async function unlockIdentity(identity, passphrase) {
    let pkcs8;
    try {
      const key = await passKey(passphrase, unb64(identity.salt), identity.iterations);
      pkcs8 = await subtle.decrypt({ name: "AES-GCM", iv: unb64(identity.iv) }, key, unb64(identity.wrappedPrivate));
    } catch (e) {
      throw new Error(t("Passphrase stimmt nicht", "Wrong passphrase"));
    }
    const priv = await subtle.importKey("pkcs8", pkcs8, ECDH, false, ["deriveBits"]);
    await store("put", "id:" + ME, { priv, pub: identity.publicKey });
    return { priv, pub: identity.publicKey };
  }

  /** Gemeinsamer Verpackungsschlüssel zweier Personen für einen Kanal und eine Version. */
  async function wrapKeyFor(myPriv, otherPubB64, channelId, version) {
    const pub = await subtle.importKey("spki", unb64(otherPubB64), ECDH, false, []);
    const bits = await subtle.deriveBits({ name: "ECDH", public: pub }, myPriv, 256);
    const hk = await subtle.importKey("raw", bits, "HKDF", false, ["deriveKey"]);
    return subtle.deriveKey({ name: "HKDF", hash: "SHA-256", salt: enc.encode(`helmvard-chat|${channelId}|${version}`), info: enc.encode("wrap") },
      hk, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
  }

  async function wrapChannelKey(channelKey, otherPub, channelId, version) {
    const raw = await subtle.exportKey("raw", channelKey);
    const iv = rand(12);
    const ct = await subtle.encrypt({ name: "AES-GCM", iv }, await wrapKeyFor(me.priv, otherPub, channelId, version), raw);
    const out = new Uint8Array(12 + ct.byteLength);
    out.set(iv);
    out.set(new Uint8Array(ct), 12);
    return b64(out);
  }

  async function unwrapChannelKey(wrapped, wrapperPub, channelId, version) {
    const all = unb64(wrapped);
    const raw = await subtle.decrypt({ name: "AES-GCM", iv: all.slice(0, 12) }, await wrapKeyFor(me.priv, wrapperPub, channelId, version), all.slice(12));
    return subtle.importKey("raw", raw, "AES-GCM", true, ["encrypt", "decrypt"]);
  }

  const aad = (channelId, version, sender) => enc.encode(`${channelId}|${version}|${sender}`);

  async function encryptMessage(key, channelId, version, text) {
    const iv = rand(12);
    const ct = await subtle.encrypt({ name: "AES-GCM", iv, additionalData: aad(channelId, version, ME) }, key, enc.encode(JSON.stringify({ t: text })));
    return { iv: b64(iv), ciphertext: b64(ct) };
  }

  async function decryptMessage(key, channelId, m) {
    const pt = await subtle.decrypt({ name: "AES-GCM", iv: unb64(m.iv), additionalData: aad(channelId, m.keyVersion, m.sender) }, key, unb64(m.ciphertext));
    return JSON.parse(dec.decode(pt)).t;
  }

  // ------------------------------------------------------------ Kanalschlüssel

  const keyCache = new Map(); // "channel:version" -> CryptoKey

  async function channelKey(channelId, version) {
    const k = `${channelId}:${version}`;
    if (keyCache.has(k)) return keyCache.get(k);
    const stored = await store("get", `ck:${ME}:${k}`);
    if (stored) keyCache.set(k, stored);
    return stored || null;
  }

  async function rememberKey(channelId, version, key) {
    keyCache.set(`${channelId}:${version}`, key);
    await store("put", `ck:${ME}:${channelId}:${version}`, key);
  }

  /** Holt fehlende eigene Schlüssel, legt bei Bedarf die aktuelle Version an und gibt Schlüssel an Mitglieder weiter, denen sie fehlen. */
  async function syncKeys(channelId) {
    const st = await api("/admin/api/chat/keys?channelId=" + channelId);
    for (const w of st.mine) {
      if (await channelKey(channelId, w.version)) continue;
      try {
        await rememberKey(channelId, w.version, await unwrapChannelKey(w.wrapped, w.wrapperPub, channelId, w.version));
      } catch (e) {
        console.warn("Helmvard chat: key version", w.version, "not readable", e);
      }
    }
    if (st.needsInit) {
      const key = await subtle.generateKey({ name: "AES-GCM", length: 256 }, true, ["encrypt", "decrypt"]);
      const wraps = [];
      for (const r of st.recipients) wraps.push({ recipient: r.username, recipientFp: r.fingerprint, wrapped: await wrapChannelKey(key, r.publicKey, channelId, st.keyVersion) });
      try {
        await api("/admin/api/chat/keys/init", { channelId, version: st.keyVersion, wraps });
        await rememberKey(channelId, st.keyVersion, key);
      } catch (e) {
        if (e.status === 409) return syncKeys(channelId); // jemand anderes war schneller
        throw e;
      }
      return st.keyVersion;
    }
    const share = [];
    for (const m of st.missing) {
      if (m.username === ME) continue;
      for (const v of m.versions) {
        const key = await channelKey(channelId, v);
        if (key) share.push({ recipient: m.username, recipientFp: m.fingerprint, version: v, wrapped: await wrapChannelKey(key, m.publicKey, channelId, v) });
      }
    }
    if (share.length) await api("/admin/api/chat/keys/share", { channelId, wraps: share }).catch(() => {});
    return st.keyVersion;
  }

  // ------------------------------------------------------------ Zustand

  let me = null; // { priv, pub }
  let state = { channels: [], people: [], canCreate: false, identity: null };
  let people = new Map();
  let active = null; // Kanal-Objekt
  let messages = []; // entschlüsselt: { id, sender, at, text, locked }
  let filter = "";

  const list = $("[data-chat-list]", root);
  const head = $("[data-chat-head]", root);
  const box = $("[data-chat-messages]", root);
  const compose = $("[data-chat-compose]", root);
  const input = $("[data-chat-input]", root);
  const membersPane = $("[data-chat-members]", root);
  const lock = $("[data-chat-lock]", root);

  const person = (u) => people.get(u) || { username: u, label: u, avatarVersion: 0 };
  const isOnline = (p) => p.lastSeenIso && Date.now() - Date.parse(p.lastSeenIso) < 3 * 60 * 1000;
  const otherOf = (ch) => ch.members.find((u) => u !== ME) || ME;
  const title = (ch) => (ch.kind === "DM" ? person(otherOf(ch)).label : ch.name);

  function avatar(u, size = "") {
    const p = person(u);
    const wrap = el("span", "member-avatar" + (isOnline(p) ? " is-online" : ""));
    if (p.avatarVersion > 0) {
      const img = el("img", "avatar " + size);
      img.src = `/admin/avatar?u=${encodeURIComponent(u)}&v=${p.avatarVersion}`;
      img.alt = "";
      wrap.appendChild(img);
    } else {
      const parts = String(p.label || u).trim().split(/\s+/);
      wrap.appendChild(el("span", "avatar " + size, ((parts[0]?.[0] || "") + (parts[1]?.[0] || "")).toUpperCase() || "?"));
    }
    return wrap;
  }

  async function loadState() {
    state = await api("/admin/api/chat/state");
    people = new Map(state.people.map((p) => [p.username, p]));
    $("[data-chat-new-channel]", root).hidden = !state.canCreate;
    if (active) active = state.channels.find((c) => c.id === active.id) || null;
    renderList();
  }

  // ------------------------------------------------------------ Einrichtung und Entsperren

  function showLock(mode) {
    lock.hidden = false;
    lock.replaceChildren();
    const card = el("form", "chat-lock-card");
    const icon = el("div", "chat-lock-icon");
    icon.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect width="18" height="11" x="3" y="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg>';
    const h = el("h2", null, mode === "setup" ? t("Chat einrichten", "Set up chat") : t("Chat entsperren", "Unlock chat"));
    const p = el("p", null, mode === "setup"
      ? t("Wähle eine Chat-Passphrase. Sie verschlüsselt deinen Schlüssel, damit nur du deine Nachrichten lesen kannst, auch auf anderen Geräten. Niemand, auch kein Admin, kann sie zurückholen.",
        "Choose a chat passphrase. It encrypts your key so only you can read your messages, also on other devices. Nobody, not even an admin, can recover it.")
      : t("Auf diesem Gerät ist dein Chat-Schlüssel noch nicht freigeschaltet. Gib deine Chat-Passphrase ein.",
        "Your chat key is not unlocked on this device yet. Enter your chat passphrase."));
    const pw = el("input", "input");
    pw.type = "password";
    pw.autocomplete = mode === "setup" ? "new-password" : "current-password";
    pw.placeholder = t("Chat-Passphrase", "Chat passphrase");
    pw.minLength = 10;
    pw.required = true;
    const pw2 = mode === "setup" ? el("input", "input") : null;
    if (pw2) {
      pw2.type = "password";
      pw2.autocomplete = "new-password";
      pw2.placeholder = t("Wiederholen", "Repeat");
      pw2.required = true;
    }
    const go = el("button", "btn btn-primary btn-block", mode === "setup" ? t("Schlüssel erzeugen", "Create key") : t("Entsperren", "Unlock"));
    go.type = "submit";
    card.append(icon, h, p, pw);
    if (pw2) card.append(pw2);
    card.append(go);
    if (mode === "unlock") {
      const reset = el("button", "btn btn-ghost btn-block", t("Passphrase vergessen? Neu einrichten", "Forgot passphrase? Set up again"));
      reset.type = "button";
      reset.addEventListener("click", async () => {
        const ok = await ask(t("Neue Schlüssel erzeugen? Bisherige Nachrichten bekommst du zurück, sobald ein Mitglied des jeweiligen Chats online ist und sie dir neu freigibt.",
          "Create new keys? You get earlier messages back as soon as a member of each chat is online and shares them with you again."), { danger: true });
        if (ok) showLock("setup");
      });
      card.append(reset);
    }
    card.addEventListener("submit", async (ev) => {
      ev.preventDefault();
      if (pw2 && pw.value !== pw2.value) return toast(t("Die Passphrasen stimmen nicht überein", "The passphrases do not match"), "error");
      if (pw.value.length < 10) return toast(t("Mindestens 10 Zeichen", "At least 10 characters"), "error");
      go.disabled = true;
      go.textContent = t("Einen Moment …", "One moment …");
      try {
        me = mode === "setup" ? await createIdentity(pw.value) : await unlockIdentity(state.identity, pw.value);
        lock.hidden = true;
        toast(mode === "setup" ? t("Dein Chat ist eingerichtet", "Your chat is set up") : t("Chat entsperrt", "Chat unlocked"), "success");
        await afterUnlock();
      } catch (e) {
        toast(e.message, "error");
        go.disabled = false;
        go.textContent = mode === "setup" ? t("Schlüssel erzeugen", "Create key") : t("Entsperren", "Unlock");
      }
    });
    lock.appendChild(card);
    pw.focus();
  }

  // ------------------------------------------------------------ Liste

  function renderList() {
    list.replaceChildren();
    const q = filter.toLowerCase();
    const sections = [
      [t("Kanäle", "Channels"), state.channels.filter((c) => c.kind === "CHANNEL")],
      [t("Direktnachrichten", "Direct messages"), state.channels.filter((c) => c.kind === "DM")],
    ];
    for (const [label, items] of sections) {
      const shown = items.filter((c) => !q || title(c).toLowerCase().includes(q));
      list.appendChild(el("div", "chat-list-label", label));
      if (!shown.length) list.appendChild(el("p", "chat-list-empty", q ? t("Keine Treffer", "No matches") : t("Noch keine", "None yet")));
      for (const c of shown) {
        const a = el("a", "chat-item" + (active?.id === c.id ? " on" : "") + (c.unread ? " unread" : ""));
        a.href = "#c" + c.id;
        a.addEventListener("click", (ev) => {
          ev.preventDefault();
          openChannel(c.id);
        });
        if (c.kind === "DM") a.appendChild(avatar(otherOf(c)));
        else a.appendChild(el("span", "chat-hash", "#"));
        const txt = el("span", "chat-item-text");
        txt.append(el("span", "chat-item-name", title(c)));
        if (c.lastMessageIso) txt.append(el("span", "chat-item-sub", rel(c.lastMessageIso)));
        a.appendChild(txt);
        if (c.unread && active?.id !== c.id) a.appendChild(el("span", "badge", String(Math.min(99, c.unread))));
        list.appendChild(a);
      }
    }
  }

  const relFmt = new Intl.RelativeTimeFormat(locale, { numeric: "auto" });
  const timeFmt = new Intl.DateTimeFormat(locale, { hour: "2-digit", minute: "2-digit" });
  const dayFmt = new Intl.DateTimeFormat(locale, { weekday: "long", day: "numeric", month: "long" });
  function rel(iso) {
    const s = (Date.parse(iso) - Date.now()) / 1000;
    if (Math.abs(s) < 60) return t("gerade eben", "just now");
    if (Math.abs(s) < 3600) return relFmt.format(Math.round(s / 60), "minute");
    if (Math.abs(s) < 86400) return relFmt.format(Math.round(s / 3600), "hour");
    return relFmt.format(Math.round(s / 86400), "day");
  }

  // ------------------------------------------------------------ Kanal öffnen und Nachrichten

  async function openChannel(id) {
    active = state.channels.find((c) => c.id === id) || null;
    messages = [];
    box.replaceChildren();
    membersPane.hidden = true;
    renderList();
    if (!active) return;
    history.replaceState(null, "", "/admin/chat#c" + id);
    renderHead();
    compose.hidden = false;
    box.appendChild(el("div", "chat-loading", t("Entschlüssele …", "Decrypting …")));
    try {
      await syncKeys(id);
      await fetchMessages();
      input.focus();
    } catch (e) {
      box.replaceChildren(el("p", "empty", e.message));
    }
  }

  function renderHead() {
    head.replaceChildren();
    const c = active;
    const left = el("div", "chat-head-title");
    if (c.kind === "DM") left.appendChild(avatar(otherOf(c), "avatar-lg"));
    else left.appendChild(el("span", "chat-hash chat-hash-lg", "#"));
    const txt = el("div");
    const name = el(c.kind === "DM" ? "a" : "span", "chat-head-name", title(c));
    if (c.kind === "DM") name.href = "/admin/profile?u=" + encodeURIComponent(otherOf(c));
    txt.append(name);
    const sub = c.kind === "DM" ? (isOnline(person(otherOf(c))) ? t("Online", "Online") : "@" + otherOf(c)) : c.topic || `${c.members.length} ${t("Mitglieder", "members")}`;
    txt.append(el("div", "chat-head-sub", sub));
    left.append(txt);
    head.append(left);
    if (c.kind === "CHANNEL") {
      const stack = el("button", "chat-stack");
      stack.type = "button";
      stack.title = t("Mitglieder", "Members");
      c.members.slice(0, 4).forEach((u) => stack.appendChild(avatar(u)));
      if (c.members.length > 4) stack.appendChild(el("span", "chat-stack-more", "+" + (c.members.length - 4)));
      stack.addEventListener("click", () => toggleMembers());
      head.append(stack);
    }
  }

  async function fetchMessages(older = false) {
    const c = active;
    if (!c) return;
    const after = older ? 0 : messages.length ? messages[messages.length - 1].id : 0;
    const before = older && messages.length ? messages[0].id : 0;
    const rows = await api(`/admin/api/chat/messages?channelId=${c.id}&after=${after}&before=${before}&limit=50`);
    const out = [];
    for (const m of rows) {
      let key = await channelKey(c.id, m.keyVersion);
      if (!key) {
        await syncKeys(c.id);
        key = await channelKey(c.id, m.keyVersion);
      }
      let text = null;
      if (key) {
        try {
          text = await decryptMessage(key, c.id, m);
        } catch (e) {
          text = null;
        }
      }
      out.push({ id: m.id, sender: m.sender, at: m.createdIso, text, locked: text == null });
    }
    if (active !== c) return;
    const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
    messages = older ? out.concat(messages) : messages.concat(out);
    renderMessages(older ? "keep" : atBottom || !after ? "bottom" : "stay", rows.length === 50 && (older || !after));
    if (!older && messages.length) markRead();
  }

  /** Nachrichten, deren Schlüssel inzwischen freigegeben wurde, nachträglich entschlüsseln. */
  async function redecryptLocked() {
    const c = active;
    if (!c || !messages.some((m) => m.locked)) return;
    const rows = await api(`/admin/api/chat/messages?channelId=${c.id}&after=${messages[0].id - 1}&limit=200`);
    const byId = new Map(rows.map((r) => [r.id, r]));
    let changed = false;
    for (const m of messages) {
      const r = byId.get(m.id);
      if (!m.locked || !r) continue;
      const key = await channelKey(c.id, r.keyVersion);
      if (!key) continue;
      try {
        m.text = await decryptMessage(key, c.id, r);
        m.locked = false;
        changed = true;
      } catch (e) {
        /* bleibt gesperrt */
      }
    }
    if (changed && active === c) renderMessages("stay", false);
  }

  let readTimer;
  function markRead() {
    clearTimeout(readTimer);
    readTimer = setTimeout(() => {
      const last = messages[messages.length - 1];
      if (!active || !last) return;
      api("/admin/api/chat/read", { channelId: active.id, lastId: last.id }).catch(() => {});
      active.unread = 0;
      renderList();
    }, 400);
  }

  function linkify(text, into) {
    const re = /\bhttps?:\/\/[^\s<>"]+/g;
    let last = 0, m;
    while ((m = re.exec(text))) {
      into.append(text.slice(last, m.index));
      const a = el("a", null, m[0]);
      a.href = m[0];
      a.target = "_blank";
      a.rel = "noopener noreferrer";
      into.append(a);
      last = m.index + m[0].length;
    }
    into.append(text.slice(last));
  }

  function renderMessages(scroll, more) {
    const prevHeight = box.scrollHeight, prevTop = box.scrollTop;
    box.replaceChildren();
    if (more) {
      const b = el("button", "btn btn-ghost btn-sm chat-more", t("Ältere Nachrichten laden", "Load older messages"));
      b.type = "button";
      b.addEventListener("click", () => fetchMessages(true));
      box.appendChild(b);
    }
    if (!messages.length) {
      const e = el("div", "chat-empty");
      e.append(el("strong", null, active.kind === "DM" ? t("Sag Hallo", "Say hello") : t("Hier beginnt #", "This is the start of #") + (active.kind === "DM" ? "" : active.name)));
      e.append(el("span", null, t("Nachrichten sind Ende-zu-Ende verschlüsselt. Nur Mitglieder dieses Chats können sie lesen.",
        "Messages are end-to-end encrypted. Only members of this chat can read them.")));
      box.appendChild(e);
    }
    let prev = null, prevDay = "";
    for (const m of messages) {
      const d = new Date(m.at);
      const day = d.toDateString();
      if (day !== prevDay) {
        const today = new Date().toDateString(), yest = new Date(Date.now() - 864e5).toDateString();
        box.appendChild(el("div", "chat-day", day === today ? t("Heute", "Today") : day === yest ? t("Gestern", "Yesterday") : dayFmt.format(d)));
        prevDay = day;
        prev = null;
      }
      const grouped = prev && prev.sender === m.sender && d - new Date(prev.at) < 5 * 60 * 1000;
      const row = el("div", "chat-msg" + (grouped ? " grouped" : "") + (m.sender === ME ? " mine" : ""));
      if (!grouped) {
        row.appendChild(avatar(m.sender));
        const meta = el("div", "chat-meta");
        const who = el("a", "chat-author", person(m.sender).label);
        who.href = "/admin/profile?u=" + encodeURIComponent(m.sender);
        meta.append(who, el("time", "chat-time", timeFmt.format(d)));
        row.appendChild(meta);
      } else {
        row.appendChild(el("time", "chat-time chat-time-side", timeFmt.format(d)));
      }
      const body = el("div", "chat-body" + (m.locked ? " locked" : ""));
      if (m.locked) body.textContent = t("Diese Nachricht ist für dich noch nicht freigegeben. Sobald ein Mitglied online ist, wird sie entschlüsselt.",
        "This message is not shared with you yet. It is decrypted as soon as a member is online.");
      else linkify(m.text, body);
      row.appendChild(body);
      box.appendChild(row);
      prev = m;
    }
    if (scroll === "bottom") box.scrollTop = box.scrollHeight;
    else if (scroll === "keep") box.scrollTop = box.scrollHeight - prevHeight + prevTop;
  }

  // ------------------------------------------------------------ Senden

  function autosize() {
    input.style.height = "auto";
    input.style.height = Math.min(200, input.scrollHeight) + "px";
  }
  input.addEventListener("input", autosize);
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" && !ev.shiftKey && !ev.isComposing) {
      ev.preventDefault();
      compose.requestSubmit();
    }
  });

  compose.addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const text = input.value.trim();
    if (!text || !active) return;
    const c = active;
    input.value = "";
    autosize();
    try {
      await send(c, text, true);
      await fetchMessages();
    } catch (e) {
      input.value = text;
      toast(e.message, "error", t("Nicht gesendet", "Not sent"));
    }
  });

  async function send(c, text, retry) {
    const version = c.keyVersion;
    let key = await channelKey(c.id, version);
    if (!key) {
      c.keyVersion = await syncKeys(c.id);
      key = await channelKey(c.id, c.keyVersion);
    }
    if (!key) throw new Error(t("Noch kein Schlüssel für diesen Chat. Ein anderes Mitglied muss einmal online sein.",
      "No key for this chat yet. Another member needs to be online once."));
    const payload = await encryptMessage(key, c.id, c.keyVersion, text);
    try {
      await api("/admin/api/chat/messages", { channelId: c.id, keyVersion: c.keyVersion, ...payload });
    } catch (e) {
      if (e.status === 409 && retry) {
        // Mitglieder haben sich geändert: neuen Schlüssel holen und noch einmal
        c.keyVersion = await syncKeys(c.id);
        return send(c, text, false);
      }
      throw e;
    }
  }

  // ------------------------------------------------------------ Mitglieder

  function toggleMembers() {
    if (!membersPane.hidden) {
      membersPane.hidden = true;
      return;
    }
    renderMembers();
    membersPane.hidden = false;
  }

  function renderMembers() {
    const c = active;
    membersPane.replaceChildren();
    const h = el("div", "chat-members-head");
    h.append(el("h3", null, t("Mitglieder", "Members") + " · " + c.members.length));
    const close = el("button", "icon-btn", "×");
    close.type = "button";
    close.setAttribute("aria-label", t("Schließen", "Close"));
    close.addEventListener("click", () => (membersPane.hidden = true));
    h.append(close);
    membersPane.append(h);
    const canManage = state.canCreate || c.createdBy === ME;
    for (const u of c.members) {
      const row = el("div", "chat-member");
      row.append(avatar(u));
      const name = el("span", "chat-member-name", person(u).label + (u === ME ? t(" (du)", " (you)") : ""));
      row.append(name);
      if (!person(u).fingerprint) row.append(el("span", "tag", t("ohne Schlüssel", "no key")));
      if (canManage && u !== ME) {
        const rm = el("button", "btn btn-sm btn-ghost", t("Entfernen", "Remove"));
        rm.type = "button";
        rm.addEventListener("click", async () => {
          if (!(await ask(t(`${person(u).label} aus #${c.name} entfernen? Künftige Nachrichten bekommen einen neuen Schlüssel.`,
            `Remove ${person(u).label} from #${c.name}? Future messages get a new key.`), { danger: true }))) return;
          await changeMembers({ remove: [u] });
        });
        row.append(rm);
      }
      membersPane.append(row);
    }
    const actions = el("div", "chat-members-actions");
    if (canManage) {
      const add = el("button", "btn btn-sm", t("Mitglieder hinzufügen", "Add members"));
      add.type = "button";
      add.addEventListener("click", () => pickPeople(t("Mitglieder hinzufügen", "Add members"), c.members, true).then((sel) => sel.length && changeMembers({ add: sel })));
      actions.append(add);
    }
    const leave = el("button", "btn btn-sm btn-ghost", t("Kanal verlassen", "Leave channel"));
    leave.type = "button";
    leave.addEventListener("click", async () => {
      if (!(await ask(t(`#${c.name} verlassen?`, `Leave #${c.name}?`), { danger: true }))) return;
      await changeMembers({ remove: [ME] });
      active = null;
      head.replaceChildren();
      box.replaceChildren();
      compose.hidden = true;
      membersPane.hidden = true;
    });
    actions.append(leave);
    membersPane.append(actions);
  }

  async function changeMembers(change) {
    try {
      await api("/admin/api/chat/members", { channelId: active.id, ...change });
      await loadState();
      if (active) {
        await syncKeys(active.id); // neuer Schlüssel nach Entfernen, Weitergabe an neue Mitglieder
        renderHead();
        renderMembers();
      }
      toast(t("Mitglieder geändert", "Members changed"), "success");
    } catch (e) {
      toast(e.message, "error");
    }
  }

  // ------------------------------------------------------------ Auswahl-Dialoge

  function pickPeople(heading, exclude = [], multi = true) {
    return new Promise((resolve) => {
      const dlg = el("dialog", "modal chat-picker");
      const f = el("form");
      f.method = "dialog";
      f.append(el("h2", null, heading));
      const search = el("input", "input");
      search.type = "search";
      search.placeholder = t("Name suchen", "Search name");
      f.append(search);
      const ul = el("div", "chat-picker-list");
      const chosen = new Set();
      const candidates = state.people.filter((p) => p.username !== ME && !exclude.includes(p.username));
      const render = () => {
        ul.replaceChildren();
        const q = search.value.toLowerCase();
        for (const p of candidates.filter((x) => !q || x.label.toLowerCase().includes(q) || x.username.toLowerCase().includes(q))) {
          const row = el("label", "chat-pick");
          const cb = el("input");
          cb.type = multi ? "checkbox" : "radio";
          cb.name = "pick";
          cb.checked = chosen.has(p.username);
          cb.addEventListener("change", () => {
            if (!multi) chosen.clear();
            cb.checked ? chosen.add(p.username) : chosen.delete(p.username);
          });
          row.append(cb, avatar(p.username), el("span", "chat-member-name", p.label));
          if (!p.fingerprint) row.append(el("span", "tag", t("noch kein Chat", "no chat yet")));
          ul.append(row);
        }
        if (!ul.children.length) ul.append(el("p", "empty", t("Niemand gefunden", "Nobody found")));
      };
      search.addEventListener("input", render);
      render();
      const row = el("div", "modal-actions");
      const cancel = el("button", "btn", t("Abbrechen", "Cancel"));
      cancel.type = "button";
      const ok = el("button", "btn btn-primary", multi ? t("Hinzufügen", "Add") : t("Chat öffnen", "Open chat"));
      ok.type = "submit";
      row.append(cancel, ok);
      f.append(ul, row);
      dlg.append(f);
      document.body.append(dlg);
      const done = (v) => {
        dlg.close();
        dlg.remove();
        resolve(v);
      };
      cancel.addEventListener("click", () => done([]));
      f.addEventListener("submit", (ev) => {
        ev.preventDefault();
        done([...chosen]);
      });
      dlg.addEventListener("cancel", (ev) => {
        ev.preventDefault();
        done([]);
      });
      dlg.showModal();
      search.focus();
    });
  }

  async function openDm(username) {
    try {
      const r = await api("/admin/api/chat/dm", { username });
      await loadState();
      await openChannel(r.id);
    } catch (e) {
      toast(e.message, "error");
    }
  }

  $("[data-chat-new-dm]", root).addEventListener("click", async () => {
    const [u] = await pickPeople(t("Neue Direktnachricht", "New direct message"), [], false);
    if (u) openDm(u);
  });

  $("[data-chat-new-channel]", root).addEventListener("click", () => {
    const dlg = el("dialog", "modal");
    const f = el("form", "stack");
    f.append(el("h2", null, t("Neuer Kanal", "New channel")));
    const name = el("input", "input");
    name.placeholder = t("Name, z. B. moderation", "Name, e.g. moderation");
    name.maxLength = 64;
    name.required = true;
    const topic = el("input", "input");
    topic.placeholder = t("Worum geht es? (optional)", "What is it about? (optional)");
    topic.maxLength = 256;
    f.append(name, topic);
    const hint = el("p", "field-hint", t("Mitglieder wählst du im nächsten Schritt.", "You pick members in the next step."));
    f.append(hint);
    const row = el("div", "modal-actions");
    const cancel = el("button", "btn", t("Abbrechen", "Cancel"));
    cancel.type = "button";
    const ok = el("button", "btn btn-primary", t("Weiter", "Next"));
    ok.type = "submit";
    row.append(cancel, ok);
    f.append(row);
    dlg.append(f);
    document.body.append(dlg);
    cancel.addEventListener("click", () => {
      dlg.close();
      dlg.remove();
    });
    f.addEventListener("submit", async (ev) => {
      ev.preventDefault();
      dlg.close();
      dlg.remove();
      const members = await pickPeople(t("Mitglieder für #", "Members for #") + name.value.trim(), [], true);
      try {
        const r = await api("/admin/api/chat/channels", { name: name.value.trim(), topic: topic.value.trim(), members });
        await loadState();
        await openChannel(r.id);
        toast(t("Kanal angelegt", "Channel created"), "success");
      } catch (e) {
        toast(e.message, "error");
      }
    });
    dlg.showModal();
    name.focus();
  });

  $("[data-chat-search]", root).addEventListener("input", (ev) => {
    filter = ev.target.value;
    renderList();
  });

  // ------------------------------------------------------------ Live

  let liveTimer;
  async function refresh() {
    try {
      await loadState();
      if (active) {
        await syncKeys(active.id);
        await redecryptLocked();
        await fetchMessages();
      }
    } catch (e) {
      /* nächster Versuch beim nächsten Ereignis */
    }
  }
  document.addEventListener("hv:live", (ev) => {
    if (!ev.detail?.includes("chat") || !me) return;
    clearTimeout(liveTimer);
    liveTimer = setTimeout(refresh, 250);
  });
  setInterval(() => me && !document.hidden && refresh(), 20000);

  // ------------------------------------------------------------ Start

  async function afterUnlock() {
    await loadState();
    const params = new URLSearchParams(location.search);
    const dm = params.get("dm");
    const hash = /^#c(\d+)$/.exec(location.hash);
    if (dm) {
      history.replaceState(null, "", "/admin/chat");
      await openDm(dm);
    } else if (hash) {
      await openChannel(Number(hash[1]));
    } else if (state.channels.length) {
      await openChannel(state.channels[0].id);
    } else {
      box.replaceChildren(el("div", "chat-empty"));
      box.firstChild.append(el("strong", null, t("Noch keine Chats", "No chats yet")),
        el("span", null, t("Starte oben links eine Direktnachricht oder lege einen Kanal an.", "Start a direct message or create a channel at the top left.")));
    }
  }

  (async () => {
    try {
      state = await api("/admin/api/chat/state");
      people = new Map(state.people.map((p) => [p.username, p]));
      renderList();
      const stored = await store("get", "id:" + ME);
      if (!state.identity) return showLock("setup");
      if (!stored || stored.pub !== state.identity.publicKey) return showLock("unlock");
      me = stored;
      await afterUnlock();
    } catch (e) {
      box.replaceChildren(el("p", "empty", e.message));
    }
  })();
})();
