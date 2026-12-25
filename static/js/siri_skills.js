// ============================================================
// NEXORA AI - Full Siri Skills & Smart Command Engine
// Covers 6 Core Siri Categories + 6 Advanced Siri Capabilities:
// 1. Device & App Control (Open Apps, Camera, Flashlight, Volume, Wi-Fi/BT)
// 2. Phone & Messaging (Contacts, Call, FaceTime, SMS, Zalo, Email, Read Messages)
// 3. Time Management (Alarms, Countdown Timers, Reminders, Calendar + .ics, Time/Date)
// 4. Information Lookup (Live Weather, Maps Directions, Unit/Currency Converter, Web Search)
// 5. Smart Home Hub (RGB Lights, Plugs, AC Temperature, HomeKit/Matter/HA Webhook)
// 6. Entertainment (Music Player, Play/Pause/Next/Prev, YouTube/Apple Music/Spotify, Podcast)
// + Advanced: Shortcuts, Announce Notifications, Personal Requests,
//             Siri Suggestions, Apple Intelligence Tools, ChatGPT Integration
// ============================================================

const SiriSkills = {
  STORAGE_KEYS: {
    ALARMS: "nexora_siri_alarms",
    REMINDERS: "nexora_siri_reminders",
    EVENTS: "nexora_siri_events",
    CONTACTS: "nexora_siri_contacts",
    SMARTHOME: "nexora_siri_smarthome",
    SHORTCUTS: "nexora_siri_shortcuts",
    SETTINGS: "nexora_siri_settings",
    USAGE: "nexora_siri_usage_stats",
    NOTIFS: "nexora_siri_notifications"
  },

  timers: [],
  activeAlarmRing: null,
  tickInterval: null,
  cameraStream: null,
  torchStream: null,
  flashlightOn: false,
  volume: 0.9,

  // Built-in ambient / synth music tracks for instant playback without external broken mp3 links
  musicState: {
    playing: false,
    trackIndex: 0,
    query: "",
    audioCtx: null,
    intervalId: null,
    gainNode: null,
    playlist: [
      { title: "Lofi Chill Focus Beat", artist: "NEXORA Studio", mode: "lofi", bpm: 78 },
      { title: "Deep Space Ambient Piano", artist: "NEXORA Soundscape", mode: "ambient", bpm: 60 },
      { title: "Cyberpunk Synthwave Pulse", artist: "NEXORA Neon", mode: "synth", bpm: 105 },
      { title: "Rain & Cafe Study Waves", artist: "NEXORA Calm", mode: "calm", bpm: 68 }
    ]
  },

  appDirectory: [
    { keys: ["youtube", "du túp", "yêu túp"], name: "YouTube", url: "https://www.youtube.com", searchUrl: "https://www.youtube.com/results?search_query=" },
    { keys: ["facebook", "phây búc", "fb"], name: "Facebook", url: "https://www.facebook.com" },
    { keys: ["zalo", "da lô"], name: "Zalo", url: "https://chat.zalo.me" },
    { keys: ["tiktok", "tik tok", "tích tốc", "tít tốc"], name: "TikTok", url: "https://www.tiktok.com", searchUrl: "https://www.tiktok.com/search?q=" },
    { keys: ["instagram", "insta"], name: "Instagram", url: "https://www.instagram.com" },
    { keys: ["gmail", "email", "thư điện tử"], name: "Gmail", url: "https://mail.google.com" },
    { keys: ["google maps", "bản đồ", "maps"], name: "Google Maps", url: "https://maps.google.com" },
    { keys: ["google", "gú gồ"], name: "Google", url: "https://www.google.com", searchUrl: "https://www.google.com/search?q=" },
    { keys: ["spotify"], name: "Spotify", url: "https://open.spotify.com", searchUrl: "https://open.spotify.com/search/" },
    { keys: ["apple music", "nhạc apple"], name: "Apple Music", url: "https://music.apple.com", searchUrl: "https://music.apple.com/search?term=" },
    { keys: ["netflix"], name: "Netflix", url: "https://www.netflix.com" },
    { keys: ["shopee"], name: "Shopee", url: "https://shopee.vn" },
    { keys: ["github"], name: "GitHub", url: "https://github.com" },
    { keys: ["chatgpt"], name: "ChatGPT", url: "https://chatgpt.com" },
    { keys: ["calendar", "google calendar"], name: "Google Calendar", url: "https://calendar.google.com" }
  ],

  // ------------------------------------------------------------
  // INITIALIZATION & PERSISTENCE
  // ------------------------------------------------------------
  init() {
    this._ensureDefaults();
    this.volume = this.getSettings().volume ?? 0.9;
    this._cachedAlarms = this._load(this.STORAGE_KEYS.ALARMS, []);
    this.startClockLoop();
    this.renderSuggestionsOnOverlay();
    // Defer currency fetch to browser idle time so startup stays instantaneous
    if (typeof requestIdleCallback === "function") {
      requestIdleCallback(() => this.loadLiveCurrencyRates(), { timeout: 3000 });
    } else {
      setTimeout(() => this.loadLiveCurrencyRates(), 1500);
    }
  },

  _cachedAlarms: [],
  liveCurrencyToVnd: null,

  async loadLiveCurrencyRates() {
    try {
      const res = await fetch("/api/siri/currency");
      if (res.ok) {
        const data = await res.json();
        if (data.success && data.rates_to_vnd) {
          this.liveCurrencyToVnd = data.rates_to_vnd;
        }
      }
    } catch {}
  },

  _load(key, fallback) {
    try {
      const raw = localStorage.getItem(key);
      return raw ? JSON.parse(raw) : fallback;
    } catch {
      return fallback;
    }
  },

  _save(key, value) {
    try {
      localStorage.setItem(key, JSON.stringify(value));
      if (key === this.STORAGE_KEYS.ALARMS) {
        this._cachedAlarms = Array.isArray(value) ? value : [];
      }
    } catch {}
  },

  _ensureDefaults() {
    if (!localStorage.getItem(this.STORAGE_KEYS.SMARTHOME)) {
      this._save(this.STORAGE_KEYS.SMARTHOME, {
        devices: [
          { id: "living_light", name: "Đèn phòng khách (RGB)", type: "light", on: false, color: "#7C5CFC", brightness: 85 },
          { id: "bedroom_light", name: "Đèn phòng ngủ", type: "light", on: false, color: "#F59E0B", brightness: 60 },
          { id: "smart_plug", name: "Ổ cắm thông minh", type: "plug", on: true },
          { id: "ac_main", name: "Điều hòa phòng chính", type: "ac", on: true, temp: 25 },
          { id: "fan_main", name: "Quạt thông minh", type: "fan", on: false }
        ],
        webhookUrl: "",
        webhookToken: ""
      });
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.SHORTCUTS)) {
      this._save(this.STORAGE_KEYS.SHORTCUTS, [
        {
          id: "morning",
          name: "Buổi sáng",
          icon: "🌅",
          desc: "Đọc giờ, kiểm tra thời tiết, bật đèn phòng khách & xem lời nhắc",
          actions: ["mấy giờ rồi", "thời tiết hôm nay", "bật đèn phòng khách", "xem lời nhắc"]
        },
        {
          id: "sleep",
          name: "Chế độ ngủ",
          icon: "🌙",
          desc: "Tắt tất cả đèn, đặt điều hòa 26 độ, đặt báo thức 7 giờ sáng",
          actions: ["tắt tất cả đèn", "đặt nhiệt độ điều hòa 26 độ", "đặt báo thức 7 giờ 00"]
        },
        {
          id: "focus",
          name: "Tập trung làm việc",
          icon: "🎯",
          desc: "Hẹn giờ Pomodoro 25 phút & phát nhạc tập trung",
          actions: ["hẹn giờ 25 phút", "phát nhạc lofi"]
        }
      ]);
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.SETTINGS)) {
      this._save(this.STORAGE_KEYS.SETTINGS, {
        announceNotifications: true,
        personalRequests: true,
        siriSuggestions: true,
        aiBackendMode: "gemini", // 'gemini' | 'chatgpt' | 'claude' | 'deepseek'
        volume: 0.9
      });
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.CONTACTS)) {
      this._save(this.STORAGE_KEYS.CONTACTS, [
        { id: 1, name: "Mẹ", phone: "0901234567", email: "" },
        { id: 2, name: "Bố", phone: "0907654321", email: "" }
      ]);
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.REMINDERS)) {
      this._save(this.STORAGE_KEYS.REMINDERS, []);
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.ALARMS)) {
      this._save(this.STORAGE_KEYS.ALARMS, []);
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.EVENTS)) {
      this._save(this.STORAGE_KEYS.EVENTS, []);
    }
    if (!localStorage.getItem(this.STORAGE_KEYS.NOTIFS)) {
      this._save(this.STORAGE_KEYS.NOTIFS, [
        { id: 1, title: "NEXORA Mipu Ready", body: "Chào mừng chủ nhân! Hãy thử nói 'Hey Mipu, thời tiết hôm nay thế nào?'", time: "Hôm nay", read: false }
      ]);
    }
  },

  getSettings() {
    return this._load(this.STORAGE_KEYS.SETTINGS, {
      announceNotifications: true,
      personalRequests: true,
      siriSuggestions: true,
      aiBackendMode: "gemini",
      volume: 0.9
    });
  },

  updateSetting(key, value) {
    const s = this.getSettings();
    s[key] = value;
    this._save(this.STORAGE_KEYS.SETTINGS, s);
    if (key === "volume") this.volume = value;
    this.renderHubIfOpen();
  },

  recordUsage(label, command) {
    const usage = this._load(this.STORAGE_KEYS.USAGE, {});
    if (!usage[command]) usage[command] = { label, command, count: 0 };
    usage[command].count += 1;
    usage[command].lastUsed = Date.now();
    this._save(this.STORAGE_KEYS.USAGE, usage);
    this.renderSuggestionsOnOverlay();
  },

  pushNotification(title, body, announce = true) {
    const notifs = this._load(this.STORAGE_KEYS.NOTIFS, []);
    notifs.unshift({
      id: Date.now(),
      title,
      body,
      time: new Date().toLocaleTimeString("vi-VN", { hour: "2-digit", minute: "2-digit" }),
      read: false
    });
    this._save(this.STORAGE_KEYS.NOTIFS, notifs.slice(0, 20));
    showToast(`🔔 ${title}: ${body}`, "info");

    if (announce && this.getSettings().announceNotifications && typeof VoiceAssistant !== "undefined") {
      if (VoiceAssistant.state !== "listening" && VoiceAssistant.state !== "thinking") {
        VoiceAssistant.speakResponse(`Thông báo mới: ${title}. ${body}`);
      }
    }
    if ("Notification" in window && Notification.permission === "granted") {
      try { new Notification(title, { body }); } catch {}
    }
  },

  // ------------------------------------------------------------
  // BACKGROUND CLOCK: ALARMS & COUNTDOWN TIMERS
  // ------------------------------------------------------------
  startClockLoop() {
    if (this.tickInterval) clearInterval(this.tickInterval);
    this.tickInterval = setInterval(() => this._tickClock(), 1000);
  },

  _tickClock() {
    // Fast-path: zero work when no timers and no enabled alarms exist!
    const hasTimers = this.timers.length > 0;
    const alarms = this._cachedAlarms || [];
    const hasEnabledAlarms = alarms.some(a => a.enabled);
    if (!hasTimers && !hasEnabledAlarms) return;

    const now = Date.now();

    // 1. Update live countdown timers
    let changedTimer = false;
    for (let i = this.timers.length - 1; i >= 0; i--) {
      const t = this.timers[i];
      if (!t.running) continue;
      const rem = Math.max(0, Math.ceil((t.endAt - now) / 1000));
      t.remainingSec = rem;
      changedTimer = true;
      if (rem <= 0) {
        this.timers.splice(i, 1);
        this._ringAlert("Hết giờ hẹn giờ!", `Bộ đếm ngược ${t.label} đã kết thúc!`);
      }
    }
    if (changedTimer) this.renderFloatingTimerWidget();

    // 2. Check scheduled alarms (only check once per minute or when enabled alarms exist)
    if (!hasEnabledAlarms) return;
    const d = new Date();
    const curHH = String(d.getHours()).padStart(2, "0");
    const curMM = String(d.getMinutes()).padStart(2, "0");
    const curKey = `${d.toDateString()}-${curHH}:${curMM}`;
    let alarmUpdated = false;
    for (const al of alarms) {
      if (al.enabled && al.time === `${curHH}:${curMM}` && al.lastTriggeredKey !== curKey) {
        al.lastTriggeredKey = curKey;
        alarmUpdated = true;
        this._ringAlert(`Báo thức ${al.time}`, al.label || "Đã đến giờ báo thức của bạn!");
      }
    }
    if (alarmUpdated) {
      this._save(this.STORAGE_KEYS.ALARMS, alarms);
      this.renderHubIfOpen();
    }
  },

  _ringAlert(title, message) {
    if (typeof VoiceAssistant !== "undefined") {
      VoiceAssistant.playTone([880, 1108, 880, 1108], 0.22, 0.14);
    }
    this.pushNotification(title, message, true);
    this.renderFloatingTimerWidget();
    this.renderHubIfOpen();
  },

  renderFloatingTimerWidget() {
    const el = document.getElementById("siri-timer-floating-widget");
    if (!el) return;
    if (!this.timers.length) {
      el.classList.add("hidden");
      el.classList.remove("flex");
      return;
    }
    el.classList.remove("hidden");
    el.classList.add("flex");
    const t = this.timers[0];
    const hrs = Math.floor(t.remainingSec / 3600);
    const mins = Math.floor((t.remainingSec % 3600) / 60);
    const secs = t.remainingSec % 60;
    const fmt = hrs > 0
      ? `${hrs}:${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`
      : `${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`;

    el.innerHTML = `
      <span class="text-amber-400">⏱️</span>
      <span class="font-mono font-bold text-white">${fmt}</span>
      <span class="text-[10px] text-slate-400 hidden sm:inline">${escapeHtml(t.label)}</span>
      <button type="button" onclick="SiriSkills.cancelTimer(${t.id})" class="ml-1 px-1.5 py-0.5 rounded bg-rose-500/20 hover:bg-rose-500/40 text-rose-300 text-[10px] font-bold">Hủy</button>
    `;
  },

  cancelTimer(id) {
    this.timers = this.timers.filter(t => t.id !== id);
    this.renderFloatingTimerWidget();
    this.renderHubIfOpen();
    showToast("Đã hủy hẹn giờ.", "info");
  },

  // ------------------------------------------------------------
  // MASTER COMMAND ROUTER (Called by VoiceAssistant & Chat)
  // Returns { handled: boolean, replyText?: string, cardHtml?: string, forwardToAI?: string, aiProvider?: string }
  // ------------------------------------------------------------
  async tryHandleCommand(rawPrompt) {
    const raw = (rawPrompt || "").trim();
    if (!raw) return { handled: false };
    // Strip polite conversational prefixes ("bây giờ hãy ...", "giúp tôi ...")
    const text = raw.replace(/^(?:(?:bây\s+giờ|hiện\s+tại|hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi|làm\s+ơn|bạn\s+hãy|vui\s+lòng)\s+)+/i, "").trim() || raw;
    const p = text.toLowerCase();

    // === 0. STANDALONE WAKE CALL ("Hey Mipu", "Mipu", "Mipu ơi" + STT variants) ===
    if (/^\s*(?:(?:hey|hi|hay|hây|hãy|hạnh|hai|ê|ơi|này|chào)\s*)?(?:mipu|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|miphu|mi[\s-]*phu|midu|mi[\s-]*du|miku|mitu|minu|misu|mivu|mibu|mi[\s-]*bu|mibo|mi[\s-]*bo|mi[\s-]*buồn|bipu|bi[\s-]*pu|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|bibô|bidu|mepu|my[\s-]*pu|vivo|vi\s*vo|nexora)(?:\s*(?:ơi|à|nhé|nha))?\s*[,.:;!?]*\s*$/i.test(text)) {
      return {
        handled: true,
        replyText: "Dạ, chủ nhân có yêu cầu gì ạ?"
      };
    }

    // === 0.5 PERMANENT CREATOR IDENTITY ===
    if (/(?:(?:người\s+(?:đã\s+)?tạo|ai\s+(?:là\s+người\s+)?(?:đã\s+)?(?:tạo|làm|viết|lập\s+trình|phát\s+triển|sinh|sáng\s+tạo)|cha\s+đẻ|cha\s+của|bố\s+của|tác\s+giả).*(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot|ai\s+này)|(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot).*(?:do\s+ai\s+tạo|được\s+ai\s+tạo|ai\s+tạo\s+ra|người\s+tạo\s+ra.*là\s+ai|cha\s+đẻ.*là\s+ai)|who\s+(?:created|made|built|invented|developed)\s+(?:you|mipu|nexora)|who\s+is\s+your\s+(?:creator|father|maker|author))/i.test(p)) {
      return {
        handled: true,
        replyText: "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
      };
    }

    // === ADVANCED 1: SHORTCUTS ===
    if (p.includes("phím tắt") || p.includes("shortcut") || p.includes("chế độ ngủ") || p.includes("buổi sáng") || p.includes("tập trung làm việc")) {
      const shortcuts = this._load(this.STORAGE_KEYS.SHORTCUTS, []);
      const matched = shortcuts.find(sc =>
        p.includes(sc.name.toLowerCase()) || p.includes(sc.id.toLowerCase())
      );
      if (matched && (p.includes("chạy") || p.includes("bật") || p.includes("kích hoạt") || p.includes("phím tắt") || p.includes("shortcut") || p.includes("chế độ ngủ") || p.includes("chào buổi sáng") || p.includes("tập trung làm việc"))) {
        return await this.runShortcut(matched.id);
      }
    }

    // === ADVANCED 5 & 6: APPLE INTELLIGENCE & CHATGPT ROUTING ===
    if (/^(hỏi\s+chatgpt|chatgpt\s+|dùng\s+chatgpt)/i.test(p)) {
      const inner = text.replace(/^(hỏi\s+chatgpt|chatgpt|dùng\s+chatgpt)[\s,.:;-]*/i, "").trim();
      if (inner) {
        this.recordUsage("Hỏi ChatGPT", `Hỏi ChatGPT ${inner.slice(0, 24)}`);
        return {
          handled: false,
          forwardToAI: `[Chế độ phân tích chuyên sâu kiểu ChatGPT / Apple Intelligence]: ${inner}`
        };
      }
    }
    if (/^(viết lại|chỉnh sửa văn phong|sửa chính tả|tóm tắt nhanh)/i.test(p)) {
      this.recordUsage("Apple Intelligence", text.slice(0, 28));
      return {
        handled: false,
        forwardToAI: `[Apple Intelligence Writing Tools - Trả lời súc tích, chuyên nghiệp, giữ nguyên ý chính]: ${text}`
      };
    }

    // === 1.0 PC POWER CONTROLS (SLEEP / SHUTDOWN / CANCEL / RESTART / WAKE & WoL) ===
    if (/(hủy\s+tắt\s+m[áấ]y|đừng\s+tắt\s+m[áấ]y|không\s+tắt\s+m[áấ]y|hủy\s+khởi\s+động|cancel\s+shutdown)/i.test(p)) {
      const r = await this.triggerSystemPower("cancel_shutdown", {}, true);
      return { handled: true, replyText: r.success ? "🛑 Dạ em đã hủy lệnh tắt máy ngay lập tức cho chủ nhân rồi ạ!" : `⚠️ ${r.error}` };
    }
    if (/(chế\s+độ\s+sleep|để\s+m[áấ]y.*(?:sleep|ngủ)|cho\s+m[áấ]y\s+ngủ|m[áấ]y\s+ngủ|ngủ\s+m[áấ]y|sleep\s+m[áấ]y|^sleep$|chế\s+độ\s+ngủ\s+(?:m[áấ]y|máy\s+tính))/i.test(p)) {
      const r = await this.triggerSystemPower("sleep", { delay_sec: 1.5 }, true);
      return {
        handled: true,
        pauseFollowUp: true,
        replyText: r.success
          ? "🌙 Dạ em sẽ đưa máy tính vào chế độ ngủ (Sleep) ngay bây giờ ạ. Chúc chủ nhân nghỉ ngơi vui vẻ!"
          : `⚠️ ${r.error}`
      };
    }
    if (/(khởi\s+động\s+lại\s+m[áấ]y|khởi\s+động\s+lại\s+máy\s+tính|restart\s+(?:m[áấ]y|pc|computer))/i.test(p)) {
      const delay = /(ngay\s+lập\s+tức|\bngay\b)/i.test(p) ? 5 : 15;
      const r = await this.triggerSystemPower("restart", { delay_sec: delay }, true);
      return {
        handled: true,
        replyText: r.success
          ? `🔄 Dạ em sẽ khởi động lại máy tính sau **${delay} giây** ạ. Nói **"Hủy tắt máy"** nếu bạn đổi ý nhé!`
          : `⚠️ ${r.error}`
      };
    }
    if (/(tắt\s+m[áấ]y(?:\s+tính)?|tắt\s+nguồn(?:\s+m[áấ]y)?|\bshutdown\b|shut\s+down)/i.test(p) && !p.includes("tắt trợ lý")) {
      const delay = /(ngay\s+lập\s+tức|\bngay\b)/i.test(p) ? 5 : 15;
      const r = await this.triggerSystemPower("shutdown", { delay_sec: delay }, true);
      return {
        handled: true,
        replyText: r.success
          ? `⏻ Dạ em sẽ tắt máy tính sau **${delay} giây** nữa ạ. Nếu đổi ý, chủ nhân chỉ cần nói **"Hủy tắt máy"** hoặc bấm nút bên dưới nhé!`
          : `⚠️ ${r.error}`,
        cardHtml: r.success
          ? `<div class="mt-2"><button type="button" onclick="SiriSkills.triggerSystemPower('cancel_shutdown')" class="px-3.5 py-1.5 rounded-xl bg-rose-500/25 hover:bg-rose-500/45 border border-rose-400/50 text-rose-200 text-xs font-bold">🛑 Hủy Tắt Máy Ngay</button></div>`
          : ""
      };
    }
    if (/(b[ậặ]t\s+m[áấ]y(?:\s+tính)?|mở\s+m[áấ]y(?:\s+tính)?|đánh\s+thức\s+m[áấ]y|b[ậặ]t\s+màn\s+hình|mở\s+màn\s+hình|wake\s+(?:up|pc|computer|on\s+lan))/i.test(p)) {
      const hM = p.match(/sau\s+(\d+)\s*(?:giờ|tiếng)/i);
      const mM = p.match(/sau\s+(\d+)\s*phút/i);
      const sM = p.match(/sau\s+(\d+)\s*giây/i);
      const wakeSec = (hM ? parseInt(hM[1], 10) * 3600 : 0) + (mM ? parseInt(mM[1], 10) * 60 : 0) + (sM ? parseInt(sM[1], 10) : 0);
      if (wakeSec > 0) {
        const r = await this.triggerSystemPower("wake_timer", { delay_seconds: wakeSec }, true);
        return {
          handled: true,
          replyText: r.success
            ? `⏰ Dạ em đã hẹn bộ đánh thức Windows tự bật máy từ chế độ Sleep sau **${wakeSec >= 60 ? Math.round(wakeSec / 60) + " phút" : wakeSec + " giây"}** rồi ạ!`
            : `⚠️ ${r.error}`
        };
      }
      const macM = p.match(/([0-9a-f]{2}[:-]){5}[0-9a-f]{2}/i);
      const savedMac = (localStorage.getItem("nexora_wol_mac") || "").trim();
      if (macM || p.includes("lan") || p.includes("từ xa")) {
        const r = await this.triggerSystemPower("wol", { mac_address: macM ? macM[0] : savedMac }, true);
        return {
          handled: true,
          replyText: r.success
            ? `⚡ Dạ em đã gửi gói tín hiệu **Wake-on-LAN** tới máy **${r.mac_address || savedMac}** để bật máy qua mạng rồi ạ!`
            : `⚠️ ${r.error}`
        };
      }
      const r = await this.triggerSystemPower("wake_screen", {}, true);
      return {
        handled: true,
        replyText: r.success
          ? "⚡ Dạ em đã bật sáng và đánh thức máy tính cho chủ nhân rồi ạ!"
          : `⚠️ ${r.error}`
      };
    }

    // === 1. DEVICE & APP CONTROL ===
    // 1.1 Camera / Take photo
    if (/(chụp ảnh|chụp hình|mở camera|mở máy ảnh|take a photo|open camera)/i.test(p)) {
      this.recordUsage("Chụp ảnh", "Chụp ảnh");
      const autoSnap = /(chụp ảnh|chụp hình|take a photo)/i.test(p);
      this.openCameraModal(autoSnap);
      return {
        handled: true,
        replyText: autoSnap
          ? "📸 Đã mở Camera! Chuẩn bị đếm ngược 3 giây để chụp ảnh cho bạn."
          : "📸 Đã mở Camera sẵn sàng! Bạn bấm nút Chụp Ảnh hoặc gửi ảnh trực tiếp cho AI phân tích nhé."
      };
    }

    // 1.2 Flashlight / Torch
    if (/(đèn pin|flashlight|torch)/i.test(p)) {
      const turnOff = /(tắt|off|đóng)/i.test(p);
      this.recordUsage("Đèn pin", turnOff ? "Tắt đèn pin" : "Bật đèn pin");
      await this.setFlashlight(!turnOff);
      return {
        handled: true,
        replyText: turnOff ? "🔦 Đã tắt đèn pin." : "🔦 Đã bật chế độ đèn pin sáng tối đa! Chạm vào màn hình hoặc nói 'Tắt đèn pin' để tắt."
      };
    }

    // 1.3 Volume Control (supports "tăng/giảm âm lượng", "âm lương", "vặn to/nhỏ", "%", "tắt tiếng", "mở tiếng")
    if (/(âm\s+lư[ợơo]ng|volume|tắt\s+(?:tiếng|loa)|mở\s+tiếng|bật\s+tiếng|mute|unmute|vặn\s+(?:to|nhỏ|lớn|bé)|cho\s+(?:to|nhỏ|lớn|bé)|(?:nói\s+)?(?:to|lớn)\s+(?:hơn|lên)|(?:nói\s+)?(?:nhỏ|bé)\s+(?:lại|hơn|xuống)|tăng\s+(?:tiếng|loa)|giảm\s+(?:tiếng|loa)|hạ\s+(?:tiếng|âm))/i.test(p)) {
      let newVol = this.volume;
      const numM = p.match(/(\d{1,3})\s*%?/);
      const isMediaPlaying = typeof OnlineAudio !== "undefined" && OnlineAudio.isPlaying;
      if (/(mở\s+tiếng|bật\s+tiếng|unmute|hết\s+tắt\s+tiếng)/i.test(p)) {
        newVol = this.volume > 0.05 ? this.volume : 0.85;
      } else if (/(tắt\s+(?:tiếng|loa)|im\s+lặng|\bmute\b)/i.test(p)) {
        newVol = 0;
      } else if (/(tối\s+đa|hết\s+cỡ|\bmax\b|100\s*%)/i.test(p)) {
        newVol = 1;
      } else if (/(tăng|to\s+(?:hơn|lên)|lớn\s+(?:hơn|lên)|vặn\s+(?:to|lớn)|cho\s+(?:to|lớn)|mở\s+to|\bup\b)/i.test(p)) {
        const step = numM ? Math.min(1, parseInt(numM[1], 10) / 100) : 0.2;
        newVol = Math.min(1, +(this.volume + step).toFixed(2));
      } else if (/(giảm|hạ|nhỏ\s+(?:lại|hơn|xuống)|bé\s+(?:lại|hơn|xuống)|vặn\s+(?:nhỏ|bé)|cho\s+(?:nhỏ|bé)|\bdown\b)/i.test(p)) {
        const step = numM ? Math.min(1, parseInt(numM[1], 10) / 100) : 0.2;
        newVol = Math.max(0.05, +(this.volume - step).toFixed(2));
      } else if (numM) {
        newVol = Math.min(1, Math.max(0, parseInt(numM[1], 10) / 100));
      }
      this.setVolume(newVol);
      const pct = Math.round(newVol * 100);
      return {
        handled: true,
        pauseFollowUp: isMediaPlaying,
        replyText: pct === 0
          ? "🔇 Dạ em đã tắt tiếng video & âm thanh rồi ạ."
          : `🔊 Dạ em đã điều chỉnh âm lượng sang mức **${pct}%** rồi ạ!`
      };
    }

    // 1.4 Wi-Fi & Bluetooth status / Web Bluetooth
    if (/(wi-fi|wifi|mạng internet|tốc độ mạng)/i.test(p) && /(bật|tắt|kiểm tra|xem|trạng thái)/i.test(p)) {
      const online = navigator.onLine;
      const conn = navigator.connection || navigator.mozConnection || navigator.webkitConnection;
      const netInfo = conn ? `Loại kết nối: **${(conn.effectiveType || "wifi").toUpperCase()}**, tốc độ ước tính **${conn.downlink || "?"} Mbps**.` : "";
      const note = /(bật|tắt)/i.test(p)
        ? "\n*(Lưu ý: Do bảo mật trình duyệt web không thể tự gạt công tắc Wi-Fi hệ điều hành, nhưng bạn có thể kiểm tra kết nối trực tiếp tại đây.)*"
        : "";
      return {
        handled: true,
        replyText: `📶 Trạng thái mạng hiện tại: **${online ? "Đang kết nối Internet ổn định" : "Ngoại tuyến (Offline)"}**. ${netInfo}${note}`
      };
    }
    if (/(bluetooth|blu tút)/i.test(p)) {
      if (navigator.bluetooth && /(kết nối|quét|tìm|bật|mở)/i.test(p)) {
        try {
          navigator.bluetooth.requestDevice({ acceptAllDevices: true }).catch(() => {});
          return {
            handled: true,
            replyText: "🔵 Đã mở hộp thoại quét thiết bị **Bluetooth** của trình duyệt cho bạn chọn kết nối!"
          };
        } catch {}
      }
      return {
        handled: true,
        replyText: "🔵 Trình duyệt web hiện không có quyền gạt công tắc Bluetooth hệ thống (trên iPhone/Windows hãy mở Trung tâm điều khiển để bật/tắt nhanh)."
      };
    }

    // 1.5 Dark / Light theme switch
    if (/(giao diện sáng|chế độ sáng|light mode)/i.test(p)) {
      document.documentElement.classList.add("light");
      localStorage.setItem("nexora_theme", "light");
      return { handled: true, replyText: "☀️ Đã chuyển sang **Giao diện Sáng (Light Mode)**." };
    }
    if (/(giao diện tối|chế độ tối|dark mode)/i.test(p)) {
      document.documentElement.classList.remove("light");
      localStorage.setItem("nexora_theme", "dark");
      return { handled: true, replyText: "🌙 Đã chuyển sang **Giao diện Tối (Dark Mode)**." };
    }

    // 1.55 Direct TikTok command ("TikTok", "mở TikTok", "xem TikTok", "lướt TikTok", "TikTok <từ khóa>", "tìm <từ khóa> trên TikTok")
    if (/(tik\s*tok|tích\s+tốc|tít\s+tốc)/i.test(p)) {
      let ttQuery = "";
      const mOn = text.match(/(?:tìm(?:\s+kiếm)?|xem|mở)\s+(.+?)\s+(?:trên|ở)\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc)/i);
      const mAfter = text.match(/(?:tik\s*tok|tích\s+tốc|tít\s+tốc)\s+(?:tìm(?:\s+kiếm)?|xem|video|về)?\s*(.+)$/i);
      if (mOn) {
        ttQuery = mOn[1].trim();
      } else if (mAfter) {
        const cand = mAfter[1].replace(/\s+(?:cho\s+tôi|giúp\s+tôi|đi|nhé|nha|ngay|luôn)$/i, "").trim();
        if (cand && !/^(?:đi|nhé|nha|ngay|luôn|cho\s+tôi|giúp\s+tôi)$/i.test(cand)) ttQuery = cand;
      }
      const targetUrl = ttQuery ? `https://www.tiktok.com/search?q=${encodeURIComponent(ttQuery)}` : "https://www.tiktok.com";
      window.open(targetUrl, "_blank", "noopener");
      this.recordUsage("Mở TikTok", ttQuery ? `TikTok ${ttQuery.slice(0, 18)}` : "Mở TikTok");
      return {
        handled: true,
        pauseFollowUp: true,
        replyText: ttQuery
          ? `🎵 Dạ em đã mở **TikTok** và tìm kiếm **"${ttQuery}"** cho chủ nhân rồi ạ!`
          : "🎵 Dạ em đã mở **TikTok** cho chủ nhân lướt rồi ạ!",
        cardHtml: this._actionLinkCard("🎵 TikTok", ttQuery ? `Tìm kiếm: ${ttQuery}` : "Trang chủ TikTok", targetUrl, "Mở TikTok")
      };
    }

    // 1.6 Open Internal NEXORA Pages & External Apps (YouTube, Facebook, Zalo, ...)
    // Skip here if user explicitly wants to play a video, song, karaoke, or radio inline!
    const isInlineMediaCmd = /(video|karaoke|bài\s+hát|mở\s+bài|phát\s+bài|nghe\s+bài|bật\s+bài|phát\s+nhạc|mở\s+nhạc|nghe\s+nhạc|bật\s+nhạc|phát\s+trực\s+tiếp|radio|đài|podcast)/i.test(p);
    if (!isInlineMediaCmd && /^(mở|vào|khởi chạy|open)\s+/i.test(p)) {
      // Internal navigation
      if (/(mipu|mi\s*pu|trung tâm điều khiển|nhà thông minh|smart home|báo thức|lời nhắc|phím tắt)/i.test(p)) {
        window.location.hash = "#/siri";
        return { handled: true, replyText: "🎛️ Đã mở **Trung Tâm Điều Khiển Mipu & Nhà Thông Minh** cho bạn!" };
      }
      if (/(dashboard|trang chủ|bảng điều khiển)/i.test(p)) {
        window.location.hash = "#/dashboard";
        return { handled: true, replyText: "🏠 Đã mở trang **Dashboard**." };
      }
      if (/(thư viện agent|agents|chuyên gia)/i.test(p)) {
        window.location.hash = "#/agents";
        return { handled: true, replyText: "🤖 Đã mở **Thư Viện AI Agents**." };
      }
      if (/(workflow|đa tác nhân)/i.test(p)) {
        window.location.hash = "#/workflows";
        return { handled: true, replyText: "⚡ Đã mở **Multi-Agent Workflow**." };
      }
      if (/(kho kiến thức|tài liệu|knowledge)/i.test(p)) {
        window.location.hash = "#/knowledge";
        return { handled: true, replyText: "📚 Đã mở **Kho Kiến Thức (RAG)**." };
      }
      if (/(hồ sơ|cài đặt|profile|settings)/i.test(p)) {
        window.location.hash = "#/profile";
        return { handled: true, replyText: "⚙️ Đã mở trang **Hồ Sơ & Cài Đặt**." };
      }

      // External apps (Facebook, Zalo, YouTube, Spotify, etc.)
      for (const app of this.appDirectory) {
        const hitKey = app.keys.find(k => p.includes(k));
        if (hitKey) {
          let targetUrl = app.url;
          let extraMsg = "";
          const searchMatch = text.match(/(?:tìm|search|xem|nghe|phát)\s+(.+)$/i);
          if (searchMatch && app.searchUrl) {
            const q = searchMatch[1].trim();
            targetUrl = app.searchUrl + encodeURIComponent(q);
            extraMsg = ` và tìm kiếm **"${q}"**`;
          }
          window.open(targetUrl, "_blank", "noopener");
          this.recordUsage(`Mở ${app.name}`, `Mở ${app.name}`);
          return {
            handled: true,
            replyText: `🚀 Đã mở **${app.name}**${extraMsg} cho bạn!`,
            cardHtml: this._actionLinkCard(`🚀 ${app.name}`, `Nhấn vào đây nếu trình duyệt chặn cửa sổ bật lên`, targetUrl, `Mở ${app.name}`)
          };
        }
      }
    }

    // === 2. PHONE, FACETIME, MESSAGING & CONTACTS ===
    // 2.1 Save contact: "Lưu danh bạ Hùng số 0912345678"
    const saveContactMatch = text.match(/(?:lưu|thêm)\s+(?:danh bạ|số điện thoại|liên hệ)\s+(.+?)\s+(?:số|sdt|là)\s+([0-9+\s.-]{8,16})/i);
    if (saveContactMatch) {
      const name = saveContactMatch[1].trim();
      const phone = saveContactMatch[2].replace(/[\s.-]/g, "");
      this.addContact(name, phone);
      return {
        handled: true,
        replyText: `📒 Đã lưu **${name}** với số điện thoại **${phone}** vào danh bạ Siri của bạn!`
      };
    }

    // 2.2 FaceTime call
    const ftMatch = text.match(/(?:gọi\s+facetime|facetime)\s+(?:cho\s+)?(.+)/i);
    if (ftMatch) {
      const target = ftMatch[1].trim();
      const resolved = this.resolveContact(target);
      const dest = resolved ? resolved.phone : target.replace(/\s+/g, "");
      const label = resolved ? `${resolved.name} (${resolved.phone})` : dest;
      const href = `facetime:${encodeURIComponent(dest)}`;
      window.location.href = href;
      this.recordUsage("Gọi FaceTime", `Gọi FaceTime cho ${resolved?.name || dest}`);
      return {
        handled: true,
        replyText: `📹 Đang kết nối cuộc gọi **FaceTime** tới **${label}**!`,
        cardHtml: this._actionLinkCard("📹 Cuộc gọi FaceTime", label, href, "Gọi FaceTime ngay")
      };
    }

    // 2.3 Phone call: "Gọi điện cho Mẹ" / "Gọi 0901234567"
    const callMatch = text.match(/^(?:gọi\s+điện|gọi\s+thoại|gọi|call)\s+(?:cho\s+|tới\s+|đến\s+)?(.+)/i);
    if (callMatch && !p.includes("mipu") && !p.includes("nexora")) {
      const target = callMatch[1].trim();
      const resolved = this.resolveContact(target);
      const phone = resolved ? resolved.phone : target.replace(/[^0-9+]/g, "");
      if (phone.length >= 3) {
        const label = resolved ? `${resolved.name} (${phone})` : phone;
        const href = `tel:${phone}`;
        window.location.href = href;
        this.recordUsage("Gọi điện", `Gọi điện cho ${resolved?.name || phone}`);
        return {
          handled: true,
          replyText: `📞 Đang thực hiện cuộc gọi tới **${label}**!`,
          cardHtml: this._actionLinkCard("📞 Gọi điện thoại", label, href, "Bấm để gọi ngay")
        };
      }
      return {
        handled: true,
        replyText: `📒 Chưa tìm thấy **"${target}"** trong danh bạ. Bạn có thể nói: *"Lưu danh bạ ${target} số 09xxxxxxxx"* để tôi ghi nhớ nhé!`
      };
    }

    // 2.4 Send SMS / Zalo / Email
    const msgMatch = text.match(/(?:nhắn\s+tin|gửi\s+tin\s+nhắn|nhắn\s+zalo|soạn\s+tin\s+nhắn)\s+(?:cho\s+|tới\s+)?(.+?)(?:\s+(?:nội\s+dung|rằng|là|:)\s+(.+))?$/i);
    if (msgMatch) {
      const isZalo = p.includes("zalo");
      const target = msgMatch[1].trim();
      const body = (msgMatch[2] || "").trim();
      const resolved = this.resolveContact(target);
      const phone = resolved ? resolved.phone : target.replace(/[^0-9+]/g, "");
      const label = resolved ? `${resolved.name} (${phone || target})` : target;
      if (isZalo && phone) {
        const url = `https://zalo.me/${phone}`;
        window.open(url, "_blank", "noopener");
        return {
          handled: true,
          replyText: `💬 Đã mở khung chat **Zalo** với **${label}**${body ? ` — nội dung: "${body}"` : ""}!`,
          cardHtml: this._actionLinkCard("💬 Nhắn Zalo", label, url, "Mở Zalo")
        };
      }
      const smsHref = `sms:${phone}${body ? `?body=${encodeURIComponent(body)}` : ""}`;
      window.location.href = smsHref;
      return {
        handled: true,
        replyText: `✉️ Đã soạn tin nhắn gửi tới **${label}**${body ? ` với nội dung: "${body}"` : ""}.`,
        cardHtml: this._actionLinkCard("✉️ Tin nhắn SMS", `${label}${body ? ` • "${body}"` : ""}`, smsHref, "Mở ứng dụng Tin nhắn")
      };
    }

    // 2.5 Read notifications / recent messages
    if (/(đọc\s+tin\s+nhắn|đọc\s+thông\s+báo|kiểm\s+tra\s+thông\s+báo|cuộc\s+gọi\s+nhỡ)/i.test(p)) {
      const notifs = this._load(this.STORAGE_KEYS.NOTIFS, []);
      if (!notifs.length) {
        return { handled: true, replyText: "🔔 Bạn hiện không có thông báo hay tin nhắn mới nào." };
      }
      const lines = notifs.slice(0, 4).map((n, i) => `${i + 1}. **${n.title}** (${n.time}): ${n.body}`).join("\n");
      return {
        handled: true,
        replyText: `🔔 Bạn có **${notifs.length}** thông báo gần nhất:\n${lines}`
      };
    }

    // === 3. TIME MANAGEMENT (TIME/DATE, TIMER, ALARM, REMINDERS, CALENDAR) ===
    // 3.1 Current time & date
    if (/(mấy\s+giờ|bây\s+giờ\s+là\s+mấy|hiện\s+tại\s+mấy\s+giờ|hôm\s+nay\s+(?:là\s+)?(?:thứ\s+mấy|ngày\s+(?:bao\s+nhiêu|mấy))|what\s+time)/i.test(p)) {
      const now = new Date();
      const days = ["Chủ Nhật", "Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy"];
      const timeStr = now.toLocaleTimeString("vi-VN", { hour: "2-digit", minute: "2-digit" });
      const dateStr = `${days[now.getDay()]}, ngày ${now.getDate()} tháng ${now.getMonth() + 1} năm ${now.getFullYear()}`;
      this.recordUsage("Xem ngày giờ", "Mấy giờ rồi");
      return {
        handled: true,
        replyText: `🕒 Bây giờ là **${timeStr}**, **${dateStr}**.`
      };
    }

    // 3.2 Countdown Timer: "Hẹn giờ 5 phút", "Đếm ngược 30 giây", "Đặt timer 1 tiếng 15 phút"
    if (/(hẹn\s+giờ|đếm\s+ngược|đặt\s+timer|timer)/i.test(p)) {
      const hM = p.match(/(\d+)\s*(?:giờ|tiếng|hour)/i);
      const mM = p.match(/(\d+)\s*(?:phút|min)/i);
      const sM = p.match(/(\d+)\s*(?:giây|sec)/i);
      const totalSec = (hM ? parseInt(hM[1], 10) * 3600 : 0) + (mM ? parseInt(mM[1], 10) * 60 : 0) + (sM ? parseInt(sM[1], 10) : 0);
      if (totalSec > 0) {
        const labelParts = [];
        if (hM) labelParts.push(`${hM[1]} giờ`);
        if (mM) labelParts.push(`${mM[1]} phút`);
        if (sM) labelParts.push(`${sM[1]} giây`);
        const label = labelParts.join(" ");
        this.addTimer(totalSec, label);
        this.recordUsage("Hẹn giờ", `Hẹn giờ ${label}`);
        return {
          handled: true,
          replyText: `⏱️ Đã bắt đầu bộ hẹn giờ đếm ngược **${label}**! Tôi sẽ đổ chuông và đọc thông báo ngay khi hết giờ.`
        };
      }
    }

    // 3.3 Alarm: "Đặt báo thức 6 giờ 30", "Báo thức lúc 07:15 đi học"
    if (/(báo\s+thức|đánh\s+thức|alarm)/i.test(p)) {
      const timeMatch = p.match(/(\d{1,2})\s*(?::|h|giờ)\s*(\d{0,2})/i);
      if (timeMatch) {
        let hh = parseInt(timeMatch[1], 10);
        const mm = timeMatch[2] ? parseInt(timeMatch[2], 10) : 0;
        if (/(chiều|tối|pm)/i.test(p) && hh < 12) hh += 12;
        if (hh >= 0 && hh <= 23 && mm >= 0 && mm <= 59) {
          const hhStr = String(hh).padStart(2, "0");
          const mmStr = String(mm).padStart(2, "0");
          const labelM = text.match(/(?:để|nhắc|với\s+nội\s+dung)\s+(.+)$/i);
          const label = labelM ? labelM[1].trim() : "Báo thức Mipu";
          this.addAlarm(`${hhStr}:${mmStr}`, label);
          this.recordUsage("Đặt báo thức", `Đặt báo thức ${hhStr}:${mmStr}`);
          return {
            handled: true,
            replyText: `⏰ Đã đặt báo thức lúc **${hhStr}:${mmStr}** (${label}) thành công!`
          };
        }
      }
    }

    // 3.4 Reminders: "Nhắc tôi ...", "Tạo lời nhắc ...", "Xem lời nhắc"
    if (/(xem\s+lời\s+nhắc|danh\s+sách\s+lời\s+nhắc|tôi\s+cần\s+làm\s+gì|việc\s+cần\s+làm)/i.test(p)) {
      const rems = this._load(this.STORAGE_KEYS.REMINDERS, []).filter(r => !r.done);
      if (!rems.length) {
        return { handled: true, replyText: "✅ Bạn đã hoàn thành hết hoặc chưa có lời nhắc nào!" };
      }
      const list = rems.map((r, i) => `${i + 1}. ${r.text}${r.time ? ` *(${r.time})*` : ""}`).join("\n");
      return {
        handled: true,
        replyText: `📝 Bạn đang có **${rems.length}** lời nhắc chưa hoàn thành:\n${list}`
      };
    }
    const remMatch = text.match(/(?:nhắc\s+tôi|tạo\s+lời\s+nhắc|thêm\s+lời\s+nhắc|ghi\s+nhắc)\s+(.+)/i);
    if (remMatch) {
      const content = remMatch[1].trim();
      this.addReminder(content);
      this.recordUsage("Tạo lời nhắc", `Nhắc tôi ${content.slice(0, 20)}`);
      return {
        handled: true,
        replyText: `📌 Đã thêm lời nhắc: **"${content}"** vào danh sách công việc của bạn!`
      };
    }

    // 3.5 Calendar Event: "Thêm sự kiện ...", "Hôm nay tôi có lịch gì?"
    if (/(hôm\s+nay\s+tôi\s+có\s+lịch|xem\s+lịch\s+sự\s+kiện|lịch\s+trình\s+của\s+tôi)/i.test(p)) {
      const evs = this._load(this.STORAGE_KEYS.EVENTS, []);
      if (!evs.length) {
        return { handled: true, replyText: "📅 Lịch trình của bạn hiện đang trống. Hãy nói *'Thêm sự kiện họp nhóm lúc 14 giờ'* để tạo mới nhé!" };
      }
      const list = evs.slice(0, 5).map((e, i) => `${i + 1}. **${e.title}** — ${e.date} ${e.time || ""}`).join("\n");
      return { handled: true, replyText: `📅 Lịch sự kiện sắp tới của bạn:\n${list}` };
    }
    const evMatch = text.match(/(?:thêm\s+sự\s+kiện|tạo\s+sự\s+kiện|đặt\s+lịch)\s+(.+)/i);
    if (evMatch) {
      const title = evMatch[1].trim();
      const ev = this.addCalendarEvent(title);
      const gcalUrl = `https://calendar.google.com/calendar/render?action=TEMPLATE&text=${encodeURIComponent(ev.title)}`;
      this.recordUsage("Thêm lịch", "Thêm sự kiện lịch");
      return {
        handled: true,
        replyText: `📅 Đã thêm sự kiện **"${ev.title}"** (${ev.date} ${ev.time}) vào Lịch NEXORA! Bạn có thể đồng bộ 1 chạm lên Google Calendar hoặc Apple Calendar.`,
        cardHtml: `
          <div class="mt-2 flex flex-wrap gap-2">
            <a href="${gcalUrl}" target="_blank" rel="noopener" class="px-3 py-1.5 rounded-xl bg-[#7C5CFC]/20 hover:bg-[#7C5CFC]/40 border border-[#7C5CFC]/40 text-violet-200 text-xs font-semibold">📅 Mở Google Calendar</a>
            <button type="button" onclick="SiriSkills.downloadICS(${ev.id})" class="px-3 py-1.5 rounded-xl bg-cyan-500/20 hover:bg-cyan-500/40 border border-cyan-400/40 text-cyan-200 text-xs font-semibold">🍎 Tải .ICS (Apple Calendar)</button>
          </div>
        `
      };
    }

    // === 4. INFORMATION LOOKUP (LIVE WEATHER, MAPS, UNIT CONVERSION, WEB SEARCH) ===
    // 4.1 Live Weather
    if (/(thời\s+tiết|nhiệt\s+độ\s+(?:ở|tại|hôm\s+nay|ngoài\s+trời)|trời\s+có\s+mưa|weather)/i.test(p) && !p.includes("điều hòa") && !p.includes("máy lạnh")) {
      const cityM = text.match(/(?:ở|tại|in)\s+([a-zA-ZÀ-ỹ0-9.\s]+?)(?:\s+(?:hôm\s+nay|bây\s+giờ|thế\s+nào|sao|không|\?)|$)/i);
      const city = cityM ? cityM[1].trim() : "Ho Chi Minh City";
      return await this.fetchLiveWeather(city);
    }

    // 4.2 Maps / Directions
    const dirMatch = text.match(/(?:chỉ\s+đường|tìm\s+đường|đường\s+đi)\s+(?:đến|tới|đi|ra)?\s*(.+)/i);
    if (dirMatch) {
      const dest = dirMatch[1].trim();
      const mapsUrl = `https://www.google.com/maps/dir/?api=1&destination=${encodeURIComponent(dest)}`;
      window.open(mapsUrl, "_blank", "noopener");
      this.recordUsage("Chỉ đường", `Chỉ đường đến ${dest.slice(0, 20)}`);
      return {
        handled: true,
        replyText: `🗺️ Đã mở chỉ đường tới **${dest}** trên **Google Maps** cho bạn!`,
        cardHtml: this._actionLinkCard("🗺️ Chỉ đường Google Maps", `Điểm đến: ${dest}`, mapsUrl, "Mở Bản Đồ")
      };
    }

    // 4.3 Unit & Currency Converter: "Đổi 10 km sang dặm", "Đổi 37 độ C sang độ F", "Đổi 100 USD sang VND"
    if (/(chuyển\s+đổi|quy\s+đổi|đổi\s+\d)/i.test(p)) {
      const conv = this.tryUnitConversion(text);
      if (conv) {
        this.recordUsage("Đổi đơn vị", text.slice(0, 24));
        return { handled: true, replyText: conv };
      }
    }

    // 4.4 Explicit Google / Internet Search: fetch REAL data from Google/Web & answer via AI!
    const googleMatch = text.match(/(?:tìm\s+kiếm\s+(?:trên\s+)?(?:google|gg|mạng|internet)|tra\s+(?:google|gg)|search\s+(?:google\s+)?|hỏi\s+(?:google|gg)|lên\s+(?:google|gg)\s+tìm)\s+(?:về\s+|cho\s+tôi\s+|giúp\s+tôi\s+)?(.+)/i);
    if (googleMatch) {
      const q = googleMatch[1].trim();
      this.recordUsage("Tra Google Live", `Tra Google ${q.slice(0, 22)}`);
      return {
        handled: false,
        forwardToAI: q,
        forceWebSearch: true
      };
    }

    // === 5. SMART HOME CONTROL (LIGHTS, RGB, PLUGS, AC TEMP, FAN) ===
    if (/(đèn|ổ\s+cắm|điều\s+hòa|máy\s+lạnh|quạt|nhà\s+thông\s+minh|nhiệt\s+độ\s+phòng)/i.test(p)) {
      const smartRes = await this.handleSmartHomeCommand(text, p);
      if (smartRes) return smartRes;
    }

    // === 6. ENTERTAINMENT (ONLINE LIVE RADIO, YOUTUBE STREAMING, DIRECT AUDIO URL, PODCAST) ===
    // 6.1 Completely close & stop video / YouTube / audio dock ("tắt video", "đóng video", "tắt youtube", "tắt nhạc")
    if (/(tắt\s+video|đóng\s+video|tắt\s+youtube|đóng\s+youtube|tắt\s+trình\s+phát|tắt\s+(?:nhạc|radio|âm\s+thanh)|stop\s+(?:video|music)|close\s+video)/i.test(p)) {
      this.pauseMusic();
      if (typeof OnlineAudio !== "undefined") OnlineAudio.stopAndHideDock();
      return { handled: true, replyText: "⏹️ Dạ em đã tắt và đóng video cho chủ nhân rồi ạ!" };
    }
    // 6.2 Pause video / music in place (can resume later)
    if (/(tạm\s+dừng\s+(?:video|nhạc|radio|phát)|dừng\s+(?:video|nhạc|radio|phát)|pause\s+(?:video|music))/i.test(p)) {
      this.pauseMusic();
      if (typeof OnlineAudio !== "undefined") OnlineAudio.pause();
      return { handled: true, replyText: "⏸️ Dạ em đã tạm dừng video lại cho chủ nhân rồi ạ." };
    }
    // 6.3 Resume video / music
    if (/(tiếp\s+tục\s+(?:video|phát|nhạc|radio)|phát\s+tiếp|bật\s+lại\s+(?:video|nhạc|radio)|resume\s+(?:video|music))/i.test(p)) {
      if (typeof OnlineAudio !== "undefined" && OnlineAudio.mode !== "idle") {
        if (!OnlineAudio.isPlaying) OnlineAudio.togglePlayPause();
        return { handled: true, pauseFollowUp: true, replyText: `▶️ Đang tiếp tục phát **${OnlineAudio.currentMeta.title}** ạ.` };
      }
      this.playMusic();
      const tr = this.musicState.playlist[this.musicState.trackIndex];
      return { handled: true, pauseFollowUp: true, replyText: `▶️ Đang tiếp tục phát **${tr.title}** — ${tr.artist}.` };
    }
    // 6.4 Next / Previous video or track
    if (/(chuyển\s+(?:video|bài|kênh)|(?:video|bài|kênh)\s+tiếp\s+theo|next\s+(?:video|song)|qua\s+(?:video|bài|kênh))/i.test(p)) {
      if (typeof OnlineAudio !== "undefined" && OnlineAudio.mode !== "idle") {
        const nxt = OnlineAudio.next();
        return { handled: true, pauseFollowUp: true, replyText: `⏭️ Đã chuyển sang **${nxt?.name || nxt?.title || OnlineAudio.currentMeta.title}** ạ!` };
      }
      const tr = this.nextTrack();
      return { handled: true, replyText: `⏭️ Đã chuyển sang bài: **${tr.title}** — ${tr.artist}.` };
    }
    if (/(?:video|bài|kênh)\s+trước|lùi\s+(?:video|bài|kênh)|previous\s+(?:video|song)/i.test(p)) {
      if (typeof OnlineAudio !== "undefined" && OnlineAudio.mode !== "idle") {
        const prv = OnlineAudio.prev();
        return { handled: true, pauseFollowUp: true, replyText: `⏮️ Đã quay lại **${prv?.name || prv?.title || OnlineAudio.currentMeta.title}** ạ!` };
      }
      const tr = this.prevTrack();
      return { handled: true, replyText: `⏮️ Đã quay lại bài: **${tr.title}** — ${tr.artist}.` };
    }

    // Play YouTube Video / Song / Karaoke directly inside NEXORA YouTube Video Player
    // Matches: "Phát video ...", "Xem video ...", "Mở video ...", "Video bài Tìm Em", "Mở bài Tìm Em",
    //          "Karaoke bài Tìm Em", "Phát trực tiếp bài Tìm Em", "YouTube bài Tìm Em"
    if (/(phát\s+video|xem\s+video|mở\s+video|bật\s+video|play\s+video|^video\s+|karaoke|phát\s+trực\s+tiếp|mở\s+bài|bật\s+bài|tìm\s+bài|^youtube\s+.+)/i.test(p)) {
      let q = text;
      if (!/karaoke/i.test(p)) {
        q = text.replace(/^(?:phát\s+trực\s+tiếp|phát\s+video|xem\s+video|mở\s+video|bật\s+video|play\s+video|video|mở\s+bài(?:\s+hát)?|bật\s+bài(?:\s+hát)?|tìm\s+bài(?:\s+hát)?|youtube(?:\s+bằng)?(?:\s+mở)?)\s*/i, "");
      }
      q = q
        .replace(/^(?:trên\s+youtube|youtube|về|bài(?:\s+hát)?|nhạc)\s+/i, "")
        .replace(/\s+(?:cho\s+tôi|giúp\s+tôi|trên\s+youtube|nhé|nha|đi|ngay)$/i, "")
        .trim() || "nhạc thư giãn 4k";
      if (typeof OnlineAudio !== "undefined") {
        const track = await OnlineAudio.playSongByVoice(q, true);
        if (track) {
          this.recordUsage("Xem video YouTube", `Xem video ${q.slice(0, 18)}`);
          return {
            handled: true,
            pauseFollowUp: true,
            replyText: `🎬 Dạ em đang mở phát video **${track.title}** trực tiếp trên giao diện NEXORA AI cho chủ nhân xem ạ!`,
            cardHtml: `
              <div class="mt-2 flex flex-wrap gap-2">
                <button type="button" onclick="OnlineAudio.toggleVideoExpand()" class="px-3 py-1.5 rounded-xl bg-[#7C5CFC]/25 hover:bg-[#7C5CFC]/45 border border-[#7C5CFC]/40 text-violet-200 text-xs font-semibold">🎬 Phóng to / Thu nhỏ</button>
                <button type="button" onclick="OnlineAudio.next()" class="px-3 py-1.5 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-semibold">⏭️ Video tiếp theo</button>
                <a href="${escapeHtml(track.watchUrl)}" target="_blank" rel="noopener" class="px-3 py-1.5 rounded-xl bg-red-500/20 hover:bg-red-500/35 border border-red-400/30 text-red-200 text-xs font-semibold">▶️ Mở tab YouTube</a>
              </div>
            `
          };
        }
      }
    }

    // Play Online Radio / Live Music Stream / Specific Song on YouTube / Direct Audio URL
    if (/(phát\s+nhạc|mở\s+nhạc|nghe\s+nhạc|bật\s+nhạc|phát\s+bài|nghe\s+bài|phát\s+radio|mở\s+radio|nghe\s+radio|mở\s+đài|nghe\s+đài|phát\s+âm\s+thanh|play\s+music|podcast)/i.test(p)) {
      // Check direct stream URL
      const urlM = text.match(/https?:\/\/\S+/i);
      if (urlM && typeof OnlineAudio !== "undefined") {
        OnlineAudio.playDirectUrl(urlM[0], "Luồng âm thanh trực tuyến");
        return { handled: true, replyText: `🔊 Dạ em đang phát trực tuyến đường dẫn âm thanh cho chủ nhân rồi ạ!` };
      }

      const isPodcast = p.includes("podcast");
      const songM = text.match(/(?:phát\s+nhạc|mở\s+nhạc|nghe\s+nhạc|phát\s+bài|nghe\s+bài|phát\s+radio|mở\s+radio|nghe\s+radio|mở\s+đài|nghe\s+đài|phát\s+âm\s+thanh|play\s+music|mở\s+podcast|nghe\s+podcast|phát\s+podcast)\s*(.*)$/i);
      const q = (songM?.[1] || "").replace(/^(trên\s+(?:apple\s+music|youtube|spotify))?\s*/i, "").trim();
      const useApple = p.includes("apple music");
      const useSpotify = p.includes("spotify");

      // Online Live Radio by Category (Vietnam / Lofi / Pop / Piano / Jazz / K-Pop / Chill)
      if (typeof OnlineAudio !== "undefined") {
        const isRadioReq = /(radio|đài|vov|rfi|trực\s+tuyến)/i.test(p);
        const catMap = [
          { rx: /(việt\s*nam|tiếng\s+việt|vov|rfi|tin\s+tức)/i, cat: "vietnam", label: "Radio Việt Nam trực tuyến" },
          { rx: /(lofi|lo-fi|học\s+bài|tập\s+trung)/i, cat: "lofi", label: "Nhạc Lofi Chill 24/7" },
          { rx: /(piano|dương\s+cầm|nhẹ\s+nhàng)/i, cat: "piano", label: "Nhạc Piano thư giãn" },
          { rx: /(jazz)/i, cat: "jazz", label: "Nhạc Jazz trực tuyến" },
          { rx: /(k-?pop|hàn\s+quốc)/i, cat: "kpop", label: "Nhạc K-Pop trực tuyến" },
          { rx: /(pop|sôi\s+động|hits)/i, cat: "pop", label: "Nhạc Pop Hits trực tuyến" },
          { rx: /(chill|thư\s+giãn|ngủ)/i, cat: "chill", label: "Nhạc Chillout 24/7" }
        ];
        const matchedCat = catMap.find(c => c.rx.test(p));

        if (isRadioReq || matchedCat || !q) {
          const chosen = matchedCat || { cat: isRadioReq ? "vietnam" : "lofi", label: isRadioReq ? "Radio Việt Nam trực tuyến" : "Nhạc Lofi trực tuyến 24/7" };
          const st = await OnlineAudio.playCategoryVoice(chosen.cat);
          this.recordUsage(chosen.label, `Phát ${chosen.label}`);
          if (st) {
            return {
              handled: true,
              pauseFollowUp: true,
              replyText: `📻 Dạ em đang phát trực tuyến **${st.name}** (${chosen.label}) ngay trên thanh phát nhạc bên dưới ạ!`,
              cardHtml: `
                <div class="mt-2 flex flex-wrap gap-2">
                  <button type="button" onclick="OnlineAudio.pause()" class="px-3 py-1.5 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-semibold">⏸️ Tạm dừng</button>
                  <button type="button" onclick="OnlineAudio.next()" class="px-3 py-1.5 rounded-xl bg-cyan-500/20 hover:bg-cyan-500/35 border border-cyan-400/40 text-cyan-200 text-xs font-semibold">⏭️ Đổi kênh khác</button>
                  <button type="button" onclick="window.location.hash='#/siri'" class="px-3 py-1.5 rounded-xl bg-[#7C5CFC]/20 hover:bg-[#7C5CFC]/40 border border-[#7C5CFC]/40 text-violet-200 text-xs font-semibold">📻 Mở Kho Radio</button>
                </div>
              `
            };
          }
        }

        // Specific song / artist / podcast -> search YouTube live & stream right inside the dock!
        const searchTerm = isPodcast ? `podcast ${q || "công nghệ AI tiếng Việt"}` : q;
        if (!useApple && !useSpotify) {
          const track = await OnlineAudio.playSongByVoice(searchTerm);
          if (track) {
            this.recordUsage("Phát trực tuyến", `Phát bài ${q.slice(0, 18)}`);
            return {
              handled: true,
              pauseFollowUp: true,
              replyText: `🎵 Dạ em đang phát trực tuyến **${track.title}** ngay trên giao diện NEXORA AI cho chủ nhân ạ!`,
              cardHtml: `
                <div class="mt-2 flex flex-wrap gap-2">
                  <button type="button" onclick="OnlineAudio.pause()" class="px-3 py-1.5 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-semibold">⏸️ Dừng phát</button>
                  <button type="button" onclick="OnlineAudio.next()" class="px-3 py-1.5 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-semibold">⏭️ Bài tiếp theo</button>
                  <a href="${escapeHtml(track.watchUrl)}" target="_blank" rel="noopener" class="px-3 py-1.5 rounded-xl bg-red-500/20 hover:bg-red-500/35 border border-red-400/30 text-red-200 text-xs font-semibold">▶️ Mở trên YouTube</a>
                </div>
              `
            };
          }
        }
      }

      const ytUrl = `https://www.youtube.com/results?search_query=${encodeURIComponent(q || "nhạc lofi chill")}`;
      const amUrl = `https://music.apple.com/search?term=${encodeURIComponent(q || "lofi")}`;
      const spUrl = `https://open.spotify.com/search/${encodeURIComponent(q || "lofi")}`;
      if (useApple) window.open(amUrl, "_blank", "noopener");
      else if (useSpotify) window.open(spUrl, "_blank", "noopener");
      else window.open(ytUrl, "_blank", "noopener");

      return {
        handled: true,
        replyText: `🎵 Đã mở nhạc **${q || "trực tuyến"}** cho chủ nhân rồi ạ!`,
        cardHtml: this._actionLinkCard("🎵 Nghe nhạc trực tuyến", q || "Nhạc trực tuyến", useApple ? amUrl : (useSpotify ? spUrl : ytUrl), "Mở ngay")
      };
    }

    // Not a local Siri device command -> fall through cleanly to Gemini AI!
    return { handled: false };
  },

  // ------------------------------------------------------------
  // HELPER IMPLEMENTATIONS
  // ------------------------------------------------------------
  _actionLinkCard(title, subtitle, href, btnLabel) {
    const isExternal = href.startsWith("http");
    return `
      <div class="mt-2.5 p-3 rounded-xl bg-slate-900/80 border border-[#22D3EE]/30 flex items-center justify-between gap-3">
        <div class="min-w-0">
          <div class="text-xs font-bold text-white truncate">${escapeHtml(title)}</div>
          <div class="text-[11px] text-slate-400 truncate">${escapeHtml(subtitle)}</div>
        </div>
        <a href="${href}" ${isExternal ? 'target="_blank" rel="noopener"' : ""} class="px-3 py-1.5 rounded-lg bg-gradient-to-r from-[#7C5CFC] to-[#22D3EE] text-white text-xs font-bold flex-shrink-0">
          ${escapeHtml(btnLabel)}
        </a>
      </div>
    `;
  },

  async triggerSystemPower(action, extra = {}, silentToast = false) {
    try {
      const payload = { action, ...extra };
      if (action === "wol" && !payload.mac_address) {
        const inp = document.getElementById("siri-wol-mac-input");
        payload.mac_address = (inp?.value || localStorage.getItem("nexora_wol_mac") || "").trim();
      }
      const res = await API.post("/api/siri/system/power", payload);
      if (!silentToast && res.success) {
        const msgMap = {
          sleep: "🌙 Đang đưa máy tính vào chế độ Sleep...",
          shutdown: `⏻ Sẽ tắt máy sau ${res.delay_sec || 15} giây (bấm 'Hủy Tắt Máy' nếu đổi ý).`,
          restart: `🔄 Sẽ khởi động lại máy sau ${res.delay_sec || 15} giây.`,
          cancel_shutdown: "🛑 Đã hủy lệnh tắt máy thành công!",
          wake_screen: "⚡ Đã bật sáng & đánh thức máy tính!",
          wol: `⚡ Đã gửi gói Wake-on-LAN tới ${res.mac_address || "máy tính"}!`,
          wake_timer: "⏰ Đã hẹn giờ tự bật máy từ chế độ Sleep!"
        };
        showToast(msgMap[action] || "Đã thực thi lệnh nguồn máy tính!", "success");
      }
      return res;
    } catch (e) {
      const msg = e.message || "Không thể điều khiển nguồn máy tính từ môi trường này.";
      if (!silentToast) showToast(msg, "warning");
      return { success: false, error: msg };
    }
  },

  async loadPowerNetworkInfo() {
    const macInp = document.getElementById("siri-wol-mac-input");
    const infoEl = document.getElementById("siri-power-lan-info");
    if (!macInp && !infoEl) return;
    const savedMac = localStorage.getItem("nexora_wol_mac") || "";
    if (macInp && savedMac && !macInp.value) macInp.value = savedMac;
    try {
      const r = await fetch("/api/siri/system/network-info").then(x => x.json());
      if (r && r.success && r.mac_address) {
        if (macInp && !macInp.value) {
          macInp.value = r.mac_address;
          localStorage.setItem("nexora_wol_mac", r.mac_address);
        }
        if (infoEl) {
          infoEl.textContent = `PC: ${r.hostname} • LAN: http://${r.lan_ip}:5000 • MAC: ${r.mac_address}`;
        }
      } else if (infoEl) {
        infoEl.textContent = "Mở http://localhost:5000 hoặc dùng Mipu chạy ngầm trên Windows để điều khiển Sleep / Tắt / Bật máy.";
      }
    } catch {}
  },

  saveWolMac() {
    const inp = document.getElementById("siri-wol-mac-input");
    const val = (inp?.value || "").trim();
    if (!val) {
      showToast("Vui lòng nhập địa chỉ MAC (VD: AA:BB:CC:DD:EE:FF).", "warning");
      return;
    }
    localStorage.setItem("nexora_wol_mac", val);
    showToast("Đã lưu địa chỉ MAC cho Wake-on-LAN!", "success");
  },

  setVolume(val) {
    this.volume = Math.max(0, Math.min(1, val));
    this.updateSetting("volume", this.volume);
    if (typeof OnlineAudio !== "undefined") OnlineAudio.setVolume(this.volume);
    if (this.musicState.gainNode && this.musicState.audioCtx) {
      this.musicState.gainNode.gain.setValueAtTime(this.volume * 0.14, this.musicState.audioCtx.currentTime);
    }
  },

  // --- Camera Capture (Voice & Button) ---
  async openCameraModal(autoSnap = false) {
    openModal("siri-camera-modal");
    const video = document.getElementById("siri-camera-video");
    const countdownEl = document.getElementById("siri-camera-countdown");
    const previewImg = document.getElementById("siri-camera-preview");
    const actionsAfter = document.getElementById("siri-camera-after-actions");

    if (previewImg) previewImg.classList.add("hidden");
    if (video) video.classList.remove("hidden");
    if (actionsAfter) actionsAfter.classList.add("hidden");

    try {
      if (this.cameraStream) {
        this.cameraStream.getTracks().forEach(t => t.stop());
      }
      this.cameraStream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "user" }, audio: false });
      if (video) {
        video.srcObject = this.cameraStream;
        await video.play();
      }
      if (autoSnap && countdownEl) {
        countdownEl.classList.remove("hidden");
        for (const n of [3, 2, 1]) {
          countdownEl.textContent = String(n);
          if (typeof VoiceAssistant !== "undefined") VoiceAssistant.playTone([600], 0.08, 0.06);
          await new Promise(r => setTimeout(r, 850));
          if (!this.cameraStream) return;
        }
        countdownEl.classList.add("hidden");
        this.captureCameraPhoto();
      }
    } catch (e) {
      showToast("Không thể truy cập Camera (vui lòng cấp quyền Camera trên trình duyệt).", "error");
    }
  },

  captureCameraPhoto() {
    const video = document.getElementById("siri-camera-video");
    const previewImg = document.getElementById("siri-camera-preview");
    const actionsAfter = document.getElementById("siri-camera-after-actions");
    if (!video || !video.videoWidth) return;

    const canvas = document.createElement("canvas");
    canvas.width = video.videoWidth;
    canvas.height = video.videoHeight;
    canvas.getContext("2d").drawImage(video, 0, 0);
    const dataUrl = canvas.toDataURL("image/png");
    this._lastCapturedPhoto = dataUrl;

    if (typeof VoiceAssistant !== "undefined") VoiceAssistant.playTone([900], 0.06, 0.09);
    if (previewImg) {
      previewImg.src = dataUrl;
      previewImg.classList.remove("hidden");
    }
    video.classList.add("hidden");
    if (actionsAfter) actionsAfter.classList.remove("hidden");
    showToast("📸 Đã chụp ảnh xong!", "success");
  },

  downloadCapturedPhoto() {
    if (!this._lastCapturedPhoto) return;
    const a = document.createElement("a");
    a.href = this._lastCapturedPhoto;
    a.download = `nexora-siri-photo-${Date.now()}.png`;
    a.click();
  },

  sendCapturedPhotoToAI() {
    if (!this._lastCapturedPhoto) return;
    this.closeCameraModal();
    window.location.hash = "#/chat";
    setTimeout(() => {
      if (typeof Chat !== "undefined") {
        Chat.attachedImage = this._lastCapturedPhoto;
        const bar = document.getElementById("chat-attachment-preview-bar");
        const thumb = document.getElementById("chat-attachment-thumb");
        const name = document.getElementById("chat-attachment-name");
        if (thumb) thumb.innerHTML = `<img src="${this._lastCapturedPhoto}" class="w-full h-full object-cover">`;
        if (name) name.textContent = "camera-capture.png";
        if (bar) bar.classList.remove("hidden");
        const inp = document.getElementById("chat-input");
        if (inp) {
          inp.value = "Hãy mô tả chi tiết bức ảnh tôi vừa chụp này.";
          inp.focus();
        }
        showToast("Đã đính kèm ảnh vào Chat! Bấm Gửi để Gemini Vision phân tích.", "success");
      }
    }, 300);
  },

  closeCameraModal() {
    if (this.cameraStream) {
      this.cameraStream.getTracks().forEach(t => t.stop());
      this.cameraStream = null;
    }
    closeModal("siri-camera-modal");
  },

  // --- Flashlight (Hardware Torch + White Screen Mode) ---
  async setFlashlight(on) {
    this.flashlightOn = on;
    const screenEl = document.getElementById("siri-flashlight-overlay");
    if (on) {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" } });
        const track = stream.getVideoTracks()[0];
        if (track && typeof track.applyConstraints === "function") {
          await track.applyConstraints({ advanced: [{ torch: true }] }).catch(() => {});
        }
        this.torchStream = stream;
      } catch {}
      if (screenEl) {
        screenEl.classList.remove("hidden");
        screenEl.classList.add("flex");
      }
    } else {
      if (this.torchStream) {
        this.torchStream.getTracks().forEach(t => t.stop());
        this.torchStream = null;
      }
      if (screenEl) {
        screenEl.classList.add("hidden");
        screenEl.classList.remove("flex");
      }
    }
  },

  // --- Contacts ---
  addContact(name, phone, email = "") {
    const contacts = this._load(this.STORAGE_KEYS.CONTACTS, []);
    const existing = contacts.find(c => c.name.toLowerCase() === name.toLowerCase());
    if (existing) {
      existing.phone = phone;
      if (email) existing.email = email;
    } else {
      contacts.push({ id: Date.now(), name, phone, email });
    }
    this._save(this.STORAGE_KEYS.CONTACTS, contacts);
    this.renderHubIfOpen();
  },

  deleteContact(id) {
    const contacts = this._load(this.STORAGE_KEYS.CONTACTS, []).filter(c => c.id !== id);
    this._save(this.STORAGE_KEYS.CONTACTS, contacts);
    this.renderHubIfOpen();
  },

  resolveContact(query) {
    const q = (query || "").toLowerCase().trim();
    const contacts = this._load(this.STORAGE_KEYS.CONTACTS, []);
    return contacts.find(c => c.name.toLowerCase() === q || q.includes(c.name.toLowerCase()));
  },

  // --- Timers, Alarms, Reminders, Events ---
  addTimer(totalSeconds, label = "") {
    const t = {
      id: Date.now(),
      label: label || `${totalSeconds} giây`,
      totalSeconds,
      remainingSec: totalSeconds,
      endAt: Date.now() + totalSeconds * 1000,
      running: true
    };
    this.timers.push(t);
    this.renderFloatingTimerWidget();
    this.renderHubIfOpen();
    return t;
  },

  addAlarm(timeHHMM, label = "Báo thức") {
    const alarms = this._load(this.STORAGE_KEYS.ALARMS, []);
    alarms.push({ id: Date.now(), time: timeHHMM, label, enabled: true, lastTriggeredKey: "" });
    this._save(this.STORAGE_KEYS.ALARMS, alarms);
    this.renderHubIfOpen();
  },

  toggleAlarm(id) {
    const alarms = this._load(this.STORAGE_KEYS.ALARMS, []);
    const al = alarms.find(a => a.id === id);
    if (al) al.enabled = !al.enabled;
    this._save(this.STORAGE_KEYS.ALARMS, alarms);
    this.renderHubIfOpen();
  },

  deleteAlarm(id) {
    this._save(this.STORAGE_KEYS.ALARMS, this._load(this.STORAGE_KEYS.ALARMS, []).filter(a => a.id !== id));
    this.renderHubIfOpen();
  },

  addReminder(text, time = "") {
    const rems = this._load(this.STORAGE_KEYS.REMINDERS, []);
    rems.unshift({ id: Date.now(), text, time, done: false });
    this._save(this.STORAGE_KEYS.REMINDERS, rems);
    this.renderHubIfOpen();
  },

  toggleReminder(id) {
    const rems = this._load(this.STORAGE_KEYS.REMINDERS, []);
    const r = rems.find(x => x.id === id);
    if (r) r.done = !r.done;
    this._save(this.STORAGE_KEYS.REMINDERS, rems);
    this.renderHubIfOpen();
  },

  deleteReminder(id) {
    this._save(this.STORAGE_KEYS.REMINDERS, this._load(this.STORAGE_KEYS.REMINDERS, []).filter(r => r.id !== id));
    this.renderHubIfOpen();
  },

  addCalendarEvent(title, dateStr = "", timeStr = "") {
    const now = new Date();
    const dStr = dateStr || now.toISOString().slice(0, 10);
    const tMatch = title.match(/(\d{1,2})\s*(?::|h|giờ)\s*(\d{0,2})/i);
    const tStr = timeStr || (tMatch ? `${String(tMatch[1]).padStart(2, "0")}:${String(tMatch[2] || "00").padStart(2, "0")}` : "09:00");
    const ev = { id: Date.now(), title, date: dStr, time: tStr };
    const evs = this._load(this.STORAGE_KEYS.EVENTS, []);
    evs.unshift(ev);
    this._save(this.STORAGE_KEYS.EVENTS, evs);
    this.renderHubIfOpen();
    return ev;
  },

  deleteCalendarEvent(id) {
    this._save(this.STORAGE_KEYS.EVENTS, this._load(this.STORAGE_KEYS.EVENTS, []).filter(e => e.id !== id));
    this.renderHubIfOpen();
  },

  downloadICS(eventId) {
    const ev = this._load(this.STORAGE_KEYS.EVENTS, []).find(e => e.id === eventId);
    if (!ev) return;
    const dt = (ev.date || new Date().toISOString().slice(0, 10)).replace(/-/g, "");
    const tm = (ev.time || "09:00").replace(":", "") + "00";
    const ics = [
      "BEGIN:VCALENDAR",
      "VERSION:2.0",
      "PRODID:-//NEXORA AI//Siri Calendar//VN",
      "BEGIN:VEVENT",
      `DTSTART:${dt}T${tm}`,
      `SUMMARY:${ev.title}`,
      "DESCRIPTION:Được tạo bằng giọng nói qua NEXORA AI Siri",
      "END:VEVENT",
      "END:VCALENDAR"
    ].join("\r\n");
    const blob = new Blob([ics], { type: "text/calendar;charset=utf-8" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = `nexora-event-${ev.id}.ics`;
    a.click();
    showToast("🍎 Đã tải file .ICS cho Apple Calendar / Outlook!", "success");
  },

  // --- Live Weather ---
  async fetchLiveWeather(city) {
    try {
      const res = await fetch(`/api/siri/weather?city=${encodeURIComponent(city)}`);
      const data = await res.json();
      if (!data.success) throw new Error(data.error || "Không lấy được thời tiết");
      this.recordUsage("Thời tiết", `Thời tiết ở ${city}`);
      const replyText = `${data.icon} Thời tiết hiện tại tại **${data.location}**: **${data.temperature}°C** (cảm giác như ${data.feels_like}°C), **${data.description}**. Độ ẩm ${data.humidity}%, gió ${data.wind_speed} km/h. Nhiệt độ hôm nay từ ${data.temp_min}°C đến ${data.temp_max}°C, khả năng mưa ${data.rain_chance}%.`;
      const cardHtml = `
        <div class="mt-2.5 p-4 rounded-2xl bg-gradient-to-br from-sky-900/50 to-indigo-950/60 border border-cyan-400/30 flex items-center justify-between gap-4">
          <div>
            <div class="text-xs font-bold text-cyan-200">${escapeHtml(data.location)}</div>
            <div class="text-3xl font-black text-white my-0.5">${data.temperature}°C</div>
            <div class="text-xs text-slate-200">${escapeHtml(data.description)}</div>
            <div class="text-[11px] text-slate-400 mt-1">💧 Độ ẩm ${data.humidity}% • 💨 Gió ${data.wind_speed} km/h • ☔ Mưa ${data.rain_chance}%</div>
          </div>
          <div class="text-5xl">${data.icon}</div>
        </div>
      `;
      return { handled: true, replyText, cardHtml };
    } catch (e) {
      return { handled: true, replyText: `⚠️ Hiện không tra cứu được thời tiết trực tuyến: ${e.message}` };
    }
  },

  // --- Instant Unit & Currency Conversion ---
  tryUnitConversion(text) {
    const m = text.match(/(\d+(?:[.,]\d+)?)\s*([a-zA-ZÀ-ỹ°]+(?:\s+[a-zA-ZÀ-ỹ]+)?)\s+(?:sang|ra|thành|đến|to)\s+([a-zA-ZÀ-ỹ°]+(?:\s+[a-zA-ZÀ-ỹ]+)?)/i);
    if (!m) return null;
    const val = parseFloat(m[1].replace(",", "."));
    const from = m[2].trim().toLowerCase();
    const to = m[3].trim().toLowerCase();

    // Temperature
    if ((from.includes("độ c") || from === "c" || from === "°c") && (to.includes("độ f") || to === "f" || to === "°f")) {
      const res = +(val * 9 / 5 + 32).toFixed(2);
      return `🌡️ **${val}°C = ${res}°F**`;
    }
    if ((from.includes("độ f") || from === "f" || from === "°f") && (to.includes("độ c") || to === "c" || to === "°c")) {
      const res = +((val - 32) * 5 / 9).toFixed(2);
      return `🌡️ **${val}°F = ${res}°C**`;
    }

    // Length (meters base)
    const lenMap = { km: 1000, m: 1, mét: 1, cm: 0.01, mm: 0.001, dặm: 1609.344, mile: 1609.344, miles: 1609.344, inch: 0.0254, ft: 0.3048, feet: 0.3048 };
    if (lenMap[from] && lenMap[to]) {
      const res = +((val * lenMap[from]) / lenMap[to]).toFixed(4);
      return `📏 **${val} ${m[2].trim()} = ${res} ${m[3].trim()}**`;
    }

    // Weight (kg base)
    const wtMap = { tấn: 1000, tạ: 100, yến: 10, kg: 1, ký: 1, g: 0.001, gram: 0.001, pound: 0.453592, lb: 0.453592, lbs: 0.453592, oz: 0.0283495 };
    if (wtMap[from] && wtMap[to]) {
      const res = +((val * wtMap[from]) / wtMap[to]).toFixed(4);
      return `⚖️ **${val} ${m[2].trim()} = ${res} ${m[3].trim()}**`;
    }

    // Currency (live VND exchange rates when loaded, fallback reference rates)
    const lr = this.liveCurrencyToVnd || {};
    const curMap = {
      vnd: 1, đồng: 1, đ: 1,
      usd: lr.usd || 26000, đô: lr.usd || 26000,
      eur: lr.eur || 28000, euro: lr.eur || 28000,
      jpy: lr.jpy || 170, yên: lr.jpy || 170,
      krw: lr.krw || 18.5, won: lr.krw || 18.5,
      cny: lr.cny || 3600, tệ: lr.cny || 3600,
      gbp: lr.gbp || 33000, bảng: lr.gbp || 33000,
      aud: lr.aud || 16800, sgd: lr.sgd || 19500, thb: lr.thb || 760
    };
    if (curMap[from] && curMap[to]) {
      const res = ((val * curMap[from]) / curMap[to]);
      const fmt = res >= 100 ? Math.round(res).toLocaleString("vi-VN") : res.toFixed(2);
      const tag = this.liveCurrencyToVnd ? "tỷ giá trực tuyến hôm nay" : "tỷ giá tham khảo";
      return `💱 **${val.toLocaleString("vi-VN")} ${m[2].trim().toUpperCase()} ≈ ${fmt} ${m[3].trim().toUpperCase()}** *(${tag})*`;
    }

    return null;
  },

  // --- Smart Home Control (Lights, RGB Color, Plug, AC Temperature, Webhook) ---
  async handleSmartHomeCommand(text, p) {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [], webhookUrl: "", webhookToken: "" });
    const devices = sh.devices || [];

    // RGB Light color change (e.g. "Đổi đèn màu xanh dương / tím / đỏ / vàng")
    const colorMap = [
      { keys: ["đỏ", "red"], hex: "#EF4444", name: "Đỏ" },
      { keys: ["xanh dương", "xanh biển", "blue"], hex: "#3B82F6", name: "Xanh dương" },
      { keys: ["xanh lá", "green"], hex: "#10B981", name: "Xanh lá" },
      { keys: ["tím", "purple", "violet"], hex: "#7C5CFC", name: "Tím" },
      { keys: ["vàng", "ấm", "warm", "yellow"], hex: "#F59E0B", name: "Vàng ấm" },
      { keys: ["hồng", "pink"], hex: "#EC4899", name: "Hồng" },
      { keys: ["trắng", "white"], hex: "#F8FAFC", name: "Trắng sáng" },
      { keys: ["xanh ngọc", "cyan"], hex: "#22D3EE", name: "Xanh ngọc" }
    ];

    if (/(đổi\s+màu|màu\s+đèn|đèn\s+màu)/i.test(p)) {
      const chosen = colorMap.find(c => c.keys.some(k => p.includes(k)));
      if (chosen) {
        const light = devices.find(d => d.id === (p.includes("phòng ngủ") ? "bedroom_light" : "living_light")) || devices.find(d => d.type === "light");
        if (light) {
          light.on = true;
          light.color = chosen.hex;
          this._save(this.STORAGE_KEYS.SMARTHOME, sh);
          await this._fireWebhook(sh, { device: light.id, action: "set_color", color: chosen.hex, on: true });
          this.renderHubIfOpen();
          return { handled: true, replyText: `🌈 Đã chuyển **${light.name}** sang màu **${chosen.name}**!` };
        }
      }
    }

    // AC Temperature control
    if (/(điều\s+hòa|máy\s+lạnh|nhiệt\s+độ)/i.test(p)) {
      const ac = devices.find(d => d.type === "ac");
      if (ac) {
        const numM = p.match(/(\d{2})\s*(?:độ|°c|c)?/);
        if (numM) {
          ac.temp = Math.min(30, Math.max(16, parseInt(numM[1], 10)));
          ac.on = true;
        } else if (/(tăng|nóng)/i.test(p)) {
          ac.temp = Math.min(30, (ac.temp || 25) + 1);
          ac.on = true;
        } else if (/(giảm|lạnh|mát)/i.test(p)) {
          ac.temp = Math.max(16, (ac.temp || 25) - 1);
          ac.on = true;
        } else if (/(tắt|off)/i.test(p)) {
          ac.on = false;
        } else if (/(bật|mở|on)/i.test(p)) {
          ac.on = true;
        }
        this._save(this.STORAGE_KEYS.SMARTHOME, sh);
        await this._fireWebhook(sh, { device: ac.id, on: ac.on, temp: ac.temp });
        this.renderHubIfOpen();
        return {
          handled: true,
          replyText: ac.on ? `❄️ Đã bật **${ac.name}** ở mức **${ac.temp}°C**!` : `❄️ Đã tắt **${ac.name}**.`
        };
      }
    }

    // Lights / Plugs / Fan ON/OFF
    const turnOn = /(bật|mở|on)/i.test(p);
    const turnOff = /(tắt|đóng|off)/i.test(p);
    if (!turnOn && !turnOff) return null;
    const nextState = turnOn && !turnOff;

    if (p.includes("tất cả đèn") || p.includes("hết đèn")) {
      devices.filter(d => d.type === "light").forEach(d => { d.on = nextState; });
      this._save(this.STORAGE_KEYS.SMARTHOME, sh);
      await this._fireWebhook(sh, { device: "all_lights", on: nextState });
      this.renderHubIfOpen();
      return { handled: true, replyText: nextState ? "💡 Đã bật **tất cả đèn thông minh** trong nhà!" : "🌑 Đã tắt **tất cả đèn thông minh**!" };
    }

    let targetDev = null;
    if (p.includes("phòng ngủ")) targetDev = devices.find(d => d.id === "bedroom_light");
    else if (p.includes("phòng khách") || p.includes("đèn")) targetDev = devices.find(d => d.id === "living_light");
    else if (p.includes("ổ cắm")) targetDev = devices.find(d => d.type === "plug");
    else if (p.includes("quạt")) targetDev = devices.find(d => d.type === "fan");

    if (targetDev) {
      targetDev.on = nextState;
      this._save(this.STORAGE_KEYS.SMARTHOME, sh);
      await this._fireWebhook(sh, { device: targetDev.id, on: nextState });
      this.renderHubIfOpen();
      this.recordUsage(nextState ? `Bật ${targetDev.name}` : `Tắt ${targetDev.name}`, `${nextState ? "Bật" : "Tắt"} ${targetDev.name}`);
      return {
        handled: true,
        replyText: `${nextState ? "💡" : "🔌"} Đã **${nextState ? "BẬT" : "TẮT"}** thiết bị **${targetDev.name}**!`
      };
    }
    return null;
  },

  async toggleSmartDevice(deviceId) {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [] });
    const dev = sh.devices.find(d => d.id === deviceId);
    if (!dev) return;
    dev.on = !dev.on;
    this._save(this.STORAGE_KEYS.SMARTHOME, sh);
    await this._fireWebhook(sh, { device: dev.id, on: dev.on, color: dev.color, temp: dev.temp });
    this.renderHubIfOpen();
    showToast(`${dev.name}: ${dev.on ? "ĐÃ BẬT" : "ĐÃ TẮT"}`, "success");
  },

  async setSmartLightColor(deviceId, hexColor) {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [] });
    const dev = sh.devices.find(d => d.id === deviceId);
    if (!dev) return;
    dev.color = hexColor;
    dev.on = true;
    this._save(this.STORAGE_KEYS.SMARTHOME, sh);
    await this._fireWebhook(sh, { device: dev.id, on: true, color: hexColor });
    this.renderHubIfOpen();
  },

  async adjustACTemp(delta) {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [] });
    const ac = sh.devices.find(d => d.type === "ac");
    if (!ac) return;
    ac.temp = Math.min(30, Math.max(16, (ac.temp || 25) + delta));
    ac.on = true;
    this._save(this.STORAGE_KEYS.SMARTHOME, sh);
    await this._fireWebhook(sh, { device: ac.id, on: true, temp: ac.temp });
    this.renderHubIfOpen();
  },

  saveSmartHomeWebhook() {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [] });
    sh.webhookUrl = document.getElementById("siri-smarthome-webhook")?.value.trim() || "";
    sh.webhookToken = document.getElementById("siri-smarthome-token")?.value.trim() || "";
    this._save(this.STORAGE_KEYS.SMARTHOME, sh);
    showToast("Đã lưu cầu nối Webhook HomeKit / Matter / Home Assistant!", "success");
  },

  async _fireWebhook(sh, payload) {
    if (!sh.webhookUrl) return;
    try {
      await API.post("/api/siri/smarthome/webhook", {
        webhook_url: sh.webhookUrl,
        bearer_token: sh.webhookToken,
        payload
      });
    } catch {}
  },

  // --- Entertainment: Built-in Web Audio Ambient Music Player ---
  playMusic(query = "") {
    if (query) {
      this.musicState.query = query;
      const q = query.toLowerCase();
      if (q.includes("piano") || q.includes("ambient")) this.musicState.trackIndex = 1;
      else if (q.includes("synth") || q.includes("neon") || q.includes("sôi động")) this.musicState.trackIndex = 2;
      else if (q.includes("mưa") || q.includes("calm") || q.includes("ngủ")) this.musicState.trackIndex = 3;
      else this.musicState.trackIndex = 0;
    }

    this.pauseMusic(true);
    this.musicState.playing = true;

    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) {
        const ctx = this.musicState.audioCtx || new AC();
        if (ctx.state === "suspended") ctx.resume();
        this.musicState.audioCtx = ctx;
        const gain = ctx.createGain();
        gain.gain.setValueAtTime(this.volume * 0.12, ctx.currentTime);
        gain.connect(ctx.destination);
        this.musicState.gainNode = gain;

        const track = this.musicState.playlist[this.musicState.trackIndex];
        const scales = {
          lofi: [261.63, 293.66, 329.63, 392.0, 440.0, 523.25],
          ambient: [220.0, 261.63, 329.63, 392.0, 493.88],
          synth: [196.0, 246.94, 293.66, 392.0, 440.0, 587.33],
          calm: [174.61, 220.0, 261.63, 329.63, 392.0]
        };
        const notes = scales[track.mode] || scales.lofi;
        let step = 0;

        const playNote = () => {
          if (!this.musicState.playing || !this.musicState.audioCtx) return;
          const now = ctx.currentTime;
          const osc = ctx.createOscillator();
          const noteGain = ctx.createGain();
          osc.type = track.mode === "synth" ? "triangle" : "sine";
          const freq = notes[(step * 2 + Math.floor(step / 3)) % notes.length];
          step++;
          osc.frequency.setValueAtTime(freq, now);
          noteGain.gain.setValueAtTime(0.0001, now);
          noteGain.gain.exponentialRampToValueAtTime(0.45, now + 0.08);
          noteGain.gain.exponentialRampToValueAtTime(0.0001, now + 1.15);
          osc.connect(noteGain);
          noteGain.connect(gain);
          osc.start(now);
          osc.stop(now + 1.2);
        };
        playNote();
        this.musicState.intervalId = setInterval(playNote, Math.round(60000 / track.bpm));
      }
    } catch {}
    this.renderHubIfOpen();
  },

  pauseMusic(silent = false) {
    this.musicState.playing = false;
    if (this.musicState.intervalId) {
      clearInterval(this.musicState.intervalId);
      this.musicState.intervalId = null;
    }
    if (!silent) this.renderHubIfOpen();
  },

  nextTrack() {
    this.musicState.trackIndex = (this.musicState.trackIndex + 1) % this.musicState.playlist.length;
    this.playMusic();
    return this.musicState.playlist[this.musicState.trackIndex];
  },

  prevTrack() {
    const len = this.musicState.playlist.length;
    this.musicState.trackIndex = (this.musicState.trackIndex - 1 + len) % len;
    this.playMusic();
    return this.musicState.playlist[this.musicState.trackIndex];
  },

  // --- Shortcuts (Automated Multi-Step Chains) ---
  async runShortcut(shortcutId) {
    const shortcuts = this._load(this.STORAGE_KEYS.SHORTCUTS, []);
    const sc = shortcuts.find(s => s.id === shortcutId);
    if (!sc) return { handled: true, replyText: "Không tìm thấy phím tắt này." };

    const outputs = [];
    for (const action of sc.actions) {
      const res = await this.tryHandleCommand(action);
      if (res && res.handled && res.replyText) {
        outputs.push(res.replyText);
      }
    }
    this.recordUsage(`Phím tắt ${sc.name}`, `Chạy phím tắt ${sc.name}`);
    return {
      handled: true,
      replyText: `${sc.icon || "⚡"} **Đã chạy Phím Tắt "${sc.name}" (${sc.actions.length} thao tác):**\n\n` + outputs.map(o => `- ${o}`).join("\n")
    };
  },

  addCustomShortcut() {
    const name = document.getElementById("siri-new-shortcut-name")?.value.trim();
    const actionsRaw = document.getElementById("siri-new-shortcut-actions")?.value.trim();
    if (!name || !actionsRaw) {
      showToast("Vui lòng nhập tên phím tắt và danh sách lệnh (ngăn cách bằng dấu ;).", "warning");
      return;
    }
    const actions = actionsRaw.split(";").map(s => s.trim()).filter(Boolean);
    const shortcuts = this._load(this.STORAGE_KEYS.SHORTCUTS, []);
    shortcuts.push({
      id: "sc_" + Date.now(),
      name,
      icon: "⚡",
      desc: actions.join(" → "),
      actions
    });
    this._save(this.STORAGE_KEYS.SHORTCUTS, shortcuts);
    document.getElementById("siri-new-shortcut-name").value = "";
    document.getElementById("siri-new-shortcut-actions").value = "";
    this.renderHubIfOpen();
    showToast(`Đã tạo phím tắt "${name}"! Bạn có thể nói "Hey Siri, chạy phím tắt ${name}".`, "success");
  },

  deleteShortcut(id) {
    this._save(this.STORAGE_KEYS.SHORTCUTS, this._load(this.STORAGE_KEYS.SHORTCUTS, []).filter(s => s.id !== id));
    this.renderHubIfOpen();
  },

  // --- Siri Suggestions (Time-of-day + Usage Habits) ---
  getSuggestions() {
    if (!this.getSettings().siriSuggestions) return [];
    const hr = new Date().getHours();
    const defaults = hr < 11
      ? [
          { label: "🌅 Chạy phím tắt Buổi sáng", cmd: "chạy phím tắt buổi sáng" },
          { label: "⛅ Thời tiết hôm nay", cmd: "thời tiết hôm nay ở TP.HCM" },
          { label: "📅 Lịch hôm nay", cmd: "hôm nay tôi có lịch gì" },
          { label: "🕒 Mấy giờ rồi", cmd: "mấy giờ rồi" }
        ]
      : hr < 18
      ? [
          { label: "🎯 Tập trung Pomodoro 25p", cmd: "chạy phím tắt tập trung làm việc" },
          { label: "⛅ Thời tiết bây giờ", cmd: "thời tiết hôm nay ở Hà Nội" },
          { label: "🎵 Phát nhạc Lofi", cmd: "phát nhạc lofi" },
          { label: "📸 Chụp ảnh nhanh", cmd: "chụp ảnh" }
        ]
      : [
          { label: "🌙 Chế độ đi ngủ", cmd: "chạy phím tắt chế độ ngủ" },
          { label: "⏰ Báo thức 7:00 sáng", cmd: "đặt báo thức 7 giờ 00" },
          { label: "💡 Đèn phòng khách tím", cmd: "đổi đèn màu tím" },
          { label: "📝 Xem lời nhắc", cmd: "xem lời nhắc" }
        ];

    const usage = Object.values(this._load(this.STORAGE_KEYS.USAGE, {}))
      .sort((a, b) => b.count - a.count)
      .slice(0, 2)
      .map(u => ({ label: `⭐ ${u.label}`, cmd: u.command }));

    const merged = [...usage, ...defaults];
    const seen = new Set();
    return merged.filter(item => {
      if (seen.has(item.cmd)) return false;
      seen.add(item.cmd);
      return true;
    }).slice(0, 5);
  },

  renderSuggestionsOnOverlay() {
    const box = document.getElementById("siri-suggestions-chips");
    if (!box) return;
    const sugs = this.getSuggestions();
    if (!sugs.length) {
      box.innerHTML = "";
      return;
    }
    box.innerHTML = sugs.map(s => `
      <button type="button" onclick="VoiceAssistant.submitVoiceQuery('${escapeHtml(s.cmd).replace(/'/g, "\\'")}')" class="px-2.5 py-1 rounded-full bg-slate-900/80 hover:bg-[#7C5CFC]/25 border border-white/10 hover:border-[#22D3EE]/50 text-[11px] text-slate-300 hover:text-white transition-all">
        ${escapeHtml(s.label)}
      </button>
    `).join("");
  },

  // ------------------------------------------------------------
  // SIRI CONTROL CENTER PAGE (#/siri) RENDERER
  // ------------------------------------------------------------
  renderHubIfOpen() {
    if (document.getElementById("view-siri") && !document.getElementById("view-siri").classList.contains("hidden")) {
      this.renderHub();
    }
  },

  renderHub() {
    const sh = this._load(this.STORAGE_KEYS.SMARTHOME, { devices: [], webhookUrl: "", webhookToken: "" });
    const alarms = this._load(this.STORAGE_KEYS.ALARMS, []);
    const reminders = this._load(this.STORAGE_KEYS.REMINDERS, []);
    const events = this._load(this.STORAGE_KEYS.EVENTS, []);
    const contacts = this._load(this.STORAGE_KEYS.CONTACTS, []);
    const shortcuts = this._load(this.STORAGE_KEYS.SHORTCUTS, []);
    const settings = this.getSettings();

    // 1. Smart Home Grid
    const shEl = document.getElementById("siri-hub-smarthome");
    if (shEl) {
      shEl.innerHTML = (sh.devices || []).map(d => {
        const icon = d.type === "light" ? "💡" : d.type === "ac" ? "❄️" : d.type === "plug" ? "🔌" : "🌀";
        const glowStyle = d.type === "light" && d.on ? `box-shadow: 0 0 22px ${d.color || "#7C5CFC"}55; border-color: ${d.color || "#7C5CFC"}88;` : "";
        return `
          <div class="p-4 rounded-2xl bg-slate-900/75 border border-white/10 transition-all" style="${glowStyle}">
            <div class="flex items-center justify-between mb-2">
              <span class="text-2xl">${icon}</span>
              <button type="button" onclick="SiriSkills.toggleSmartDevice('${d.id}')" class="px-3 py-1 rounded-full text-[11px] font-bold ${d.on ? "bg-emerald-500/20 text-emerald-300 border border-emerald-400/40" : "bg-slate-800 text-slate-400 border border-white/10"}">
                ${d.on ? "ĐANG BẬT" : "ĐÃ TẮT"}
              </button>
            </div>
            <div class="text-xs font-bold text-slate-100">${escapeHtml(d.name)}</div>
            ${d.type === "light" ? `
              <div class="flex items-center gap-1.5 mt-3">
                ${["#7C5CFC", "#22D3EE", "#F59E0B", "#EC4899", "#10B981", "#F8FAFC"].map(c => `
                  <button type="button" onclick="SiriSkills.setSmartLightColor('${d.id}', '${c}')" class="w-5 h-5 rounded-full border ${d.color === c ? "border-white scale-110" : "border-white/20"}" style="background:${c}" title="Đổi màu đèn"></button>
                `).join("")}
              </div>
            ` : ""}
            ${d.type === "ac" ? `
              <div class="flex items-center justify-between mt-3 bg-slate-950/60 rounded-xl px-2.5 py-1.5 border border-white/5">
                <button type="button" onclick="SiriSkills.adjustACTemp(-1)" class="w-6 h-6 rounded-lg bg-slate-800 hover:bg-slate-700 text-white font-bold">-</button>
                <span class="text-sm font-mono font-bold text-cyan-300">${d.temp || 25}°C</span>
                <button type="button" onclick="SiriSkills.adjustACTemp(1)" class="w-6 h-6 rounded-lg bg-slate-800 hover:bg-slate-700 text-white font-bold">+</button>
              </div>
            ` : ""}
          </div>
        `;
      }).join("");
      const whInput = document.getElementById("siri-smarthome-webhook");
      const tkInput = document.getElementById("siri-smarthome-token");
      if (whInput && !whInput.value) whInput.value = sh.webhookUrl || "";
      if (tkInput && !tkInput.value) tkInput.value = sh.webhookToken || "";
    }

    // 2. Alarms & Timers
    const alEl = document.getElementById("siri-hub-alarms");
    if (alEl) {
      alEl.innerHTML = alarms.length
        ? alarms.map(a => `
            <div class="flex items-center justify-between p-3 rounded-xl bg-slate-900/70 border border-white/5">
              <div>
                <div class="text-base font-mono font-bold text-white">${escapeHtml(a.time)}</div>
                <div class="text-[11px] text-slate-400">${escapeHtml(a.label)}</div>
              </div>
              <div class="flex items-center gap-2">
                <button type="button" onclick="SiriSkills.toggleAlarm(${a.id})" class="px-2.5 py-1 rounded-lg text-[10px] font-bold ${a.enabled ? "bg-emerald-500/20 text-emerald-300" : "bg-slate-800 text-slate-500"}">${a.enabled ? "BẬT" : "TẮT"}</button>
                <button type="button" onclick="SiriSkills.deleteAlarm(${a.id})" class="p-1 text-slate-400 hover:text-rose-400">✕</button>
              </div>
            </div>
          `).join("")
        : `<p class="text-xs text-slate-500">Chưa có báo thức. Thử nói: "Hey Mipu, đặt báo thức 6 giờ 30".</p>`;
    }

    // 3. Reminders & Calendar Events
    const remEl = document.getElementById("siri-hub-reminders");
    if (remEl) {
      const remHtml = reminders.map(r => `
        <div class="flex items-center justify-between p-2.5 rounded-xl bg-slate-900/70 border border-white/5">
          <label class="flex items-center gap-2 text-xs cursor-pointer ${r.done ? "line-through text-slate-500" : "text-slate-200"}">
            <input type="checkbox" ${r.done ? "checked" : ""} onchange="SiriSkills.toggleReminder(${r.id})" class="rounded">
            <span>${escapeHtml(r.text)}</span>
          </label>
          <button type="button" onclick="SiriSkills.deleteReminder(${r.id})" class="text-slate-500 hover:text-rose-400 text-xs">✕</button>
        </div>
      `).join("");
      const evHtml = events.map(e => `
        <div class="flex items-center justify-between p-2.5 rounded-xl bg-[#7C5CFC]/10 border border-[#7C5CFC]/25">
          <div class="text-xs text-slate-200">
            <span class="font-bold text-cyan-300">📅 ${escapeHtml(e.title)}</span>
            <span class="text-[10px] text-slate-400 ml-1">(${escapeHtml(e.date)} ${escapeHtml(e.time)})</span>
          </div>
          <div class="flex items-center gap-1.5">
            <button type="button" onclick="SiriSkills.downloadICS(${e.id})" class="px-2 py-0.5 rounded bg-cyan-500/20 text-cyan-300 text-[10px] font-bold">.ICS</button>
            <button type="button" onclick="SiriSkills.deleteCalendarEvent(${e.id})" class="text-slate-400 hover:text-rose-400 text-xs">✕</button>
          </div>
        </div>
      `).join("");
      remEl.innerHTML = (remHtml + evHtml) || `<p class="text-xs text-slate-500">Chưa có lời nhắc hoặc sự kiện. Nói: "Nhắc tôi nộp bài tập" hoặc "Thêm sự kiện họp nhóm".</p>`;
    }

    // 4. Contacts (Call / FaceTime / SMS / Zalo)
    const ctEl = document.getElementById("siri-hub-contacts");
    if (ctEl) {
      ctEl.innerHTML = contacts.map(c => `
        <div class="flex items-center justify-between p-3 rounded-xl bg-slate-900/70 border border-white/5 gap-2">
          <div class="min-w-0">
            <div class="text-xs font-bold text-white truncate">${escapeHtml(c.name)}</div>
            <div class="text-[11px] font-mono text-slate-400">${escapeHtml(c.phone)}</div>
          </div>
          <div class="flex items-center gap-1 flex-shrink-0">
            <a href="tel:${escapeHtml(c.phone)}" class="px-2 py-1 rounded-lg bg-emerald-500/20 text-emerald-300 text-[10px] font-bold" title="Gọi điện">📞</a>
            <a href="facetime:${escapeHtml(c.phone)}" class="px-2 py-1 rounded-lg bg-sky-500/20 text-sky-300 text-[10px] font-bold" title="FaceTime">📹</a>
            <a href="sms:${escapeHtml(c.phone)}" class="px-2 py-1 rounded-lg bg-violet-500/20 text-violet-300 text-[10px] font-bold" title="Nhắn tin">✉️</a>
            <a href="https://zalo.me/${escapeHtml(c.phone)}" target="_blank" rel="noopener" class="px-2 py-1 rounded-lg bg-blue-500/20 text-blue-300 text-[10px] font-bold" title="Zalo">Z</a>
            <button type="button" onclick="SiriSkills.deleteContact(${c.id})" class="p-1 text-slate-500 hover:text-rose-400 text-xs">✕</button>
          </div>
        </div>
      `).join("");
    }

    // 5. Shortcuts
    this.loadPowerNetworkInfo();
    const scEl = document.getElementById("siri-hub-shortcuts");
    if (scEl) {
      scEl.innerHTML = shortcuts.map(sc => `
        <div class="p-3.5 rounded-2xl bg-slate-900/70 border border-white/10 hover:border-[#7C5CFC]/50 transition-all flex items-center justify-between gap-3">
          <div class="min-w-0">
            <div class="text-xs font-bold text-white">${sc.icon || "⚡"} ${escapeHtml(sc.name)}</div>
            <div class="text-[11px] text-slate-400 truncate">${escapeHtml(sc.desc)}</div>
          </div>
          <div class="flex items-center gap-1.5 flex-shrink-0">
            <button type="button" onclick="SiriSkills.runShortcutFromHub('${sc.id}')" class="px-3 py-1.5 rounded-xl bg-gradient-to-r from-[#7C5CFC] to-[#22D3EE] text-white text-[11px] font-bold">Chạy</button>
            <button type="button" onclick="SiriSkills.deleteShortcut('${sc.id}')" class="p-1 text-slate-500 hover:text-rose-400 text-xs">✕</button>
          </div>
        </div>
      `).join("");
    }

    // 6. Online Audio Streaming & Music Player Status
    if (typeof OnlineAudio !== "undefined") {
      OnlineAudio.renderHubStatus();
      OnlineAudio.renderStationsList();
    }

    // 7. Advanced Settings Checkboxes
    const chkAnn = document.getElementById("siri-set-announce");
    const chkPer = document.getElementById("siri-set-personal");
    const chkSug = document.getElementById("siri-set-suggestions");
    const selAi = document.getElementById("siri-set-ai-engine");
    if (chkAnn) chkAnn.checked = !!settings.announceNotifications;
    if (chkPer) chkPer.checked = !!settings.personalRequests;
    if (chkSug) chkSug.checked = !!settings.siriSuggestions;
    if (selAi) selAi.value = settings.aiBackendMode || "gemini";

    this.renderSuggestionsOnOverlay();
    if (typeof lucide !== "undefined") lucide.createIcons();
  },

  async runShortcutFromHub(id) {
    const res = await this.runShortcut(id);
    if (res && res.replyText) {
      showToast(`Đã chạy phím tắt thành công!`, "success");
      if (typeof VoiceAssistant !== "undefined") {
        VoiceAssistant.openOverlay();
        VoiceAssistant.updateTranscriptUI(`Chạy phím tắt`, false);
        VoiceAssistant.updateResponseUI(res.replyText);
        if (VoiceAssistant.autoSpeak) VoiceAssistant.speakResponse(res.replyText);
      }
    }
  },

  quickAddContactFromHub() {
    const name = document.getElementById("siri-contact-name")?.value.trim();
    const phone = document.getElementById("siri-contact-phone")?.value.trim();
    if (!name || !phone) {
      showToast("Nhập tên và số điện thoại liên hệ.", "warning");
      return;
    }
    this.addContact(name, phone);
    document.getElementById("siri-contact-name").value = "";
    document.getElementById("siri-contact-phone").value = "";
    showToast(`Đã thêm ${name} vào danh bạ Siri!`, "success");
  },

  quickAddAlarmFromHub() {
    const t = document.getElementById("siri-alarm-time")?.value;
    const lbl = document.getElementById("siri-alarm-label")?.value.trim() || "Báo thức Siri";
    if (!t) {
      showToast("Chọn giờ báo thức.", "warning");
      return;
    }
    this.addAlarm(t, lbl);
    document.getElementById("siri-alarm-label").value = "";
    showToast(`⏰ Đã đặt báo thức lúc ${t}!`, "success");
  },

  quickAddReminderFromHub() {
    const txt = document.getElementById("siri-rem-text")?.value.trim();
    if (!txt) return;
    this.addReminder(txt);
    document.getElementById("siri-rem-text").value = "";
    showToast("📌 Đã thêm lời nhắc!", "success");
  },

  async runAppleIntelligenceTool(mode) {
    const input = document.getElementById("siri-apple-intel-input")?.value.trim();
    const out = document.getElementById("siri-apple-intel-output");
    if (!input) {
      showToast("Vui lòng nhập văn bản cần xử lý thông minh.", "warning");
      return;
    }
    const promptMap = {
      rewrite: `Hãy viết lại đoạn văn sau cho chuyên nghiệp, mạch lạc và lịch sự hơn bằng tiếng Việt:\n\n${input}`,
      summarize: `Hãy tóm tắt ngắn gọn các ý chính quan trọng nhất của nội dung sau bằng tiếng Việt:\n\n${input}`,
      proofread: `Hãy kiểm tra, sửa lỗi chính tả, ngữ pháp và cải thiện câu chữ cho đoạn văn sau:\n\n${input}`,
      translate: `Hãy dịch mượt mà, chuẩn ngữ cảnh đoạn văn sau sang tiếng Anh (nếu là tiếng Việt) hoặc sang tiếng Việt (nếu là tiếng Anh):\n\n${input}`
    };
    if (out) {
      out.classList.remove("hidden");
      out.innerHTML = `<span class="text-xs text-cyan-300 animate-pulse">✨ Apple / NEXORA Intelligence đang xử lý...</span>`;
    }
    try {
      const res = await API.post("/api/agents/sandbox-test", {
        system_instructions: "Bạn là công cụ Writing Tools thuộc Apple Intelligence / NEXORA Intelligence. Trả kết quả trực tiếp, sắc bén, trình bày đẹp.",
        ai_model: "gemini-flash-lite-latest",
        prompt: promptMap[mode] || input
      });
      if (out) {
        out.innerHTML = typeof Chat !== "undefined" ? Chat.parseMarkdown(res.response || "") : escapeHtml(res.response || "");
      }
    } catch (e) {
      if (out) out.innerHTML = `<span class="text-xs text-rose-400">Lỗi: ${escapeHtml(e.message)}</span>`;
    }
  }
};

document.addEventListener("DOMContentLoaded", () => SiriSkills.init());
