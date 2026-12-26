// ============================================================
// NEXORA AI - iPhone Siri-Style Hands-Free Voice Assistant
// Wake words: "Hey Siri", "Hay Seri", "Hey Nexora", "Này Nexora", "Nexora ơi"
// Supports: Continuous Wake-Word Listening, Push-to-Talk, Live Transcript,
//           Streaming AI Response & Natural Vietnamese Sentence-Chunked TTS
// ============================================================

const VoiceAssistant = {
  state: "idle", // 'idle' | 'standby' | 'listening' | 'thinking' | 'speaking'
  wakeWordEnabled: false,
  autoSpeak: true,
  continuousFollowUp: true,
  liveWebSearch: true,
  lang: "vi-VN",
  voiceStyle: "cute_vi", // 'cute_vi' | 'sweet_vi' | 'cute_en'

  recognition: null,
  restartTimer: null,
  silenceTimer: null,
  noSpeechTimer: null,
  ttsKeepAliveTimer: null,
  currentAudio: null,
  currentAudioUrl: null,
  audioCtx: null,
  micStream: null,
  analyser: null,
  levelAnimFrame: null,

  activeCommandText: "",
  commandCapturedAt: 0,
  ignoreNextEnd: false,
  ttsQueue: [],
  ttsCancelled: false,
  availableVoices: [],

  WAKE_GREETING: "Dạ, chủ nhân có yêu cầu gì ạ?",
  cachedGreetingBlob: null,
  cachedGreetingStyle: null,

  // Flexible wake-word patterns covering "Hey Mipu", "Mipu", "Mipu ơi" + real Vietnamese/English STT acoustic matches
  wakeRegexList: [
    /(?:^|[\s,.;!?])(?:hey|hi|hay|hây|hãy|hạnh|hai|ảnh|ê|ơi|này|chào)\s*(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|mi[\s-]*pô|miphu|mi[\s-]*phu|meepo|meepoo|meebo|meep|midu|mi[\s-]*du|miku|mitu|minu|misu|mivu|miu|mimi|baby[\s-]*boo|mini[\s-]*world|mibu|mi[\s-]*bu|mibo|mi[\s-]*bo|máy[\s-]*bo|mivo|mi[\s-]*v[oô]|mi[\s-]*buồn|bipu|bi[\s-]*pu|bipo|bi[\s-]*po|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|b[iíìị][\s-]*b[oôuú]|bibô|b[íì][\s-]*bô|bidu|vipu|vibu|mepu|my[\s-]*pu|vivo|vi\s*vo|nexora|net\s*sora|nec\s*sora|trợ\s*lý)(?:[\s,.:;!?]+|$)/i,
    /(?:^|[\s,.;!?])(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|miphu|meepo|meebo|midu|mi[\s-]*du|miku|mitu|miu|mimi|mibu|mibo|máy[\s-]*bo|mi[\s-]*buồn|bibo|bi[\s-]*bo|bibu|b[íì][\s-]*bô|bidu|vivo|vi\s*vo|nexora|trợ\s*lý)\s*(?:ơi|à|nhé|nha)(?:[\s,.:;!?]+|$)/i,
    /(?:^|[\s,.;!?])(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|mi[\s-]*pô|miphu|mi[\s-]*phu|meepo|meepoo|meebo|meep|midu|mi[\s-]*du|miku|mitu|minu|misu|mivu|miu|mimi|baby[\s-]*boo|mini[\s-]*world|mibu|mi[\s-]*bu|mibo|mi[\s-]*bo|máy[\s-]*bo|mi[\s-]*buồn|bipu|bi[\s-]*pu|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|bibô|b[íì][\s-]*bô|bidu|mepu|my[\s-]*pu|hey\s*mipu|hey\s*nexora)(?:[\s,.:;!?]+|$)/i,
    /^\s*(?:vivo|vi\s*vo)(?:\s+(?:mở|bật|tắt|dừng|phát|xem|tìm)\b.*|[\s,.:;!?]*$)/i
  ],

  standaloneWakeRegex: /^\s*(?:(?:hey|hi|hay|hây|hãy|hạnh|hai|ảnh|ê|ơi|này|chào)\s*)?(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|mi[\s-]*pô|miphu|mi[\s-]*phu|meepo|meepoo|meebo|meep|midu|mi[\s-]*du|miku|mitu|minu|misu|mivu|miu|mimi|baby[\s-]*boo|mini[\s-]*world|mibu|mi[\s-]*bu|mibo|mi[\s-]*bo|máy[\s-]*bo|mivo|mi[\s-]*v[oô]|mi[\s-]*buồn|bipu|bi[\s-]*pu|bipo|bi[\s-]*po|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|b[iíìị][\s-]*b[oôuú]|bibô|b[íì][\s-]*bô|bidu|vipu|vibu|mepu|my[\s-]*pu|vivo|vi\s*vo|nexora|net\s*sora|nec\s*sora)(?:\s*(?:ơi|à|nhé|nha))?\s*[,.:;!?]*\s*$/i,

  // Hands-free direct video & volume voice commands allowed in standby even without saying "Hey Seri"
  directMediaControlRegex: /^\s*(?:(?:hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi)\s+)*(?:hủy\s+tắt\s+m[áấ]y|đừng\s+tắt\s+m[áấ]y|b[ậặ]t\s+m[áấ]y|đánh\s+thức\s+m[áấ]y|b[ậặ]t\s+màn\s+hình|(?:mở|xem|lướt|vào|bật)\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc)|tik\s*tok|tích\s+tốc|tít\s+tốc|tắt\s+video|đóng\s+video|tắt\s+youtube|dừng\s+video|tạm\s+dừng\s+video|tiếp\s+tục\s+video|tắt\s+nhạc|dừng\s+nhạc|(?:tăng|giảm|hạ|chỉnh|đặt)\s+âm\s+lư[ợơo]ng(?:\s+(?:lên|xuống|thêm|tối\s+đa|\d{1,3}\s*%?))?|(?:vặn|mở|cho)\s+(?:to|nhỏ|lớn|bé)(?:\s+(?:lên|xuống|lại|hơn))?|tắt\s+tiếng|tắt\s+loa|mở\s+tiếng|bật\s+tiếng)(?:\s+(?:đi|nhé|nha|lên|xuống|lại|ngay|giúp\s+tôi|cho\s+tôi))*\s*[.!?]*\s*$/i,

  init() {
    this.autoSpeak = localStorage.getItem("nexora_voice_autospeak") !== "false";
    this.continuousFollowUp = localStorage.getItem("nexora_voice_followup") !== "false";
    this.liveWebSearch = localStorage.getItem("nexora_voice_websearch") !== "false";
    this.lang = localStorage.getItem("nexora_voice_lang") || "vi-VN";
    this.voiceStyle = localStorage.getItem("nexora_voice_style") || "cute_vi";

    this.loadVoices();
    if ("speechSynthesis" in window) {
      window.speechSynthesis.onvoiceschanged = () => this.loadVoices();
    }

    // Preload instant cute female audio for "Dạ, chủ nhân có yêu cầu gì ạ?"
    setTimeout(() => this.preloadGreetingAudio(), 1200);

    // Global keyboard shortcuts: Alt + S to summon Siri overlay, Esc to close
    document.addEventListener("keydown", (e) => {
      if (e.altKey && e.key.toLowerCase() === "s") {
        e.preventDefault();
        this.activateDirectListening();
      } else if (e.key === "Escape" && this.isOverlayOpen()) {
        this.closeOverlay();
      }
    });

    this.syncControlsUI();
  },

  isSupported() {
    return !!(window.SpeechRecognition || window.webkitSpeechRecognition);
  },

  loadVoices() {
    if (!("speechSynthesis" in window)) return;
    const voices = window.speechSynthesis.getVoices() || [];
    if (voices.length) {
      this.availableVoices = voices;
    }
  },

  pickBestVoice(langCode) {
    if (!this.availableVoices.length) this.loadVoices();
    const prefix = (langCode || "vi-VN").toLowerCase().slice(0, 2);
    const matching = this.availableVoices.filter(v => (v.lang || "").toLowerCase().startsWith(prefix));
    if (!matching.length) return null;

    // Strictly avoid male voices (Microsoft An, NamMinh, David, Mark, George, Daniel, Guy)
    const maleBlocked = ["namminh", "nam minh", "microsoft an", " an ", " an-", "minh", "david", "mark", "george", "daniel", "guy", "male"];
    const femaleOnly = matching.filter(v => {
      const n = ` ${(v.name || "").toLowerCase()} `;
      return !maleBlocked.some(b => n.includes(b));
    });
    const pool = femaleOnly.length ? femaleOnly : matching;

    // Strongly prefer cute/natural female voices
    const preferredFemale = ["hoaimy", "hoai my", "google tiếng việt", "google vietnamese", "linh", "mai", "lan", "ana", "jenny", "aria", "samantha", "zira", "female"];
    for (const kw of preferredFemale) {
      const found = pool.find(v => (v.name || "").toLowerCase().includes(kw));
      if (found) return found;
    }
    return pool[0];
  },

  async preloadGreetingAudio() {
    if (typeof API !== "undefined" && API.isStaticMode()) return;
    try {
      const style = this.voiceStyle || "cute_vi";
      if (this.cachedGreetingBlob && this.cachedGreetingStyle === style) return;
      const blob = await this._fetchNeuralAudioBlob(this.WAKE_GREETING);
      if (blob && blob.size > 1000) {
        this.cachedGreetingBlob = blob;
        this.cachedGreetingStyle = style;
      }
    } catch {}
  },

  async respondToWakeCall(spokenText = "Hey Mipu") {
    this.clearTimers();
    this.stopRecognition();
    this.stopMicVisualizer();
    this.activeCommandText = "";
    this.playWakeChime();
    this.openOverlay();
    this.updateTranscriptUI(spokenText, false);
    this.updateResponseUI(`🌸 **${this.WAKE_GREETING}**`);

    const resumeListeningAfter = () => {
      setTimeout(() => {
        if (this.isOverlayOpen()) {
          this.enterListeningMode("", true);
        }
      }, 250);
    };

    if (!this.autoSpeak) {
      resumeListeningAfter();
      return;
    }

    // Play pre-cached cute female greeting instantly (0ms delay!) if ready
    if (this.cachedGreetingBlob && this.cachedGreetingStyle === (this.voiceStyle || "cute_vi")) {
      try {
        this.stopSpeaking();
        this.ttsCancelled = false;
        this.setState("speaking");
        const url = URL.createObjectURL(this.cachedGreetingBlob);
        this.currentAudioUrl = url;
        const audio = new Audio(url);
        audio.volume = typeof SiriSkills !== "undefined" ? SiriSkills.volume : 1.0;
        const curStyle = this.voiceStyle || "cute_vi";
        const isSweetWav = (this.cachedGreetingBlob.type || "").includes("wav");
        if (isSweetWav) {
          audio.preservesPitch = true;
          audio.playbackRate = 1.0;
        } else if (curStyle === "cute_vi" || curStyle === "sweet_vi" || curStyle === "cute_en") {
          audio.preservesPitch = false;
          audio.mozPreservesPitch = false;
          audio.webkitPreservesPitch = false;
          audio.playbackRate = 1.045;
        } else {
          audio.preservesPitch = true;
          audio.playbackRate = 1.0;
        }
        this.currentAudio = audio;
        await new Promise((resolve) => {
          audio.onended = resolve;
          audio.onerror = resolve;
          audio.play().catch(resolve);
        });
        URL.revokeObjectURL(url);
        this.currentAudioUrl = null;
        this.currentAudio = null;
        if (!this.ttsCancelled) resumeListeningAfter();
        return;
      } catch {}
    }

    // Fallback to normal cute female TTS endpoint
    this.speakResponse(this.WAKE_GREETING, resumeListeningAfter);
  },

  setVoiceStyle(style) {
    this.voiceStyle = style || "cute_vi";
    this.cachedGreetingBlob = null;
    localStorage.setItem("nexora_voice_style", this.voiceStyle);
    this.syncControlsUI();
    this.preloadGreetingAudio();
    const labelMap = {
      cute_vi: "🌸 Giọng Nữ Đáng Yêu (Ngọt ngào)",
      sweet_vi: "💖 Giọng Nữ Dịu Dàng (Tự nhiên)",
      hoaimy_vi: "✨ Hoài My Neural (Giọng nữ miền Bắc)",
      cute_en: "🎀 Giọng Nữ English Dễ Thương"
    };
    showToast(`Đã đổi giọng sang: ${labelMap[this.voiceStyle] || this.voiceStyle}`, "success");
    this.speakResponse(
      this.voiceStyle === "cute_en"
        ? "Hi! I am Mipu, your cute Nexora voice assistant!"
        : "Dạ, em Mipu chào chủ nhân ạ! Giọng nữ đáng yêu đã sẵn sàng trò chuyện cùng chủ nhân rồi nè!"
    );
  },

  // ------------------------------------------------------------
  // SYNTHESIZED iOS SIRI-STYLE CHIMES (Web Audio API)
  // ------------------------------------------------------------
  _ensureAudioCtx() {
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return null;
      if (!this.audioCtx) this.audioCtx = new AC();
      if (this.audioCtx.state === "suspended") this.audioCtx.resume();
      return this.audioCtx;
    } catch {
      return null;
    }
  },

  playTone(freqs, durationSec = 0.14, volume = 0.08) {
    const ctx = this._ensureAudioCtx();
    if (!ctx) return;
    const now = ctx.currentTime;
    freqs.forEach((f, idx) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = "sine";
      osc.frequency.setValueAtTime(f, now + idx * 0.085);
      gain.gain.setValueAtTime(0.0001, now + idx * 0.085);
      gain.gain.exponentialRampToValueAtTime(volume, now + idx * 0.085 + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.0001, now + idx * 0.085 + durationSec);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(now + idx * 0.085);
      osc.stop(now + idx * 0.085 + durationSec + 0.02);
    });
  },

  playWakeChime() {
    // Classic ascending double-chime like "Hey Siri"
    this.playTone([523.25, 783.99], 0.16, 0.09);
  },

  playSendChime() {
    this.playTone([659.25], 0.1, 0.06);
  },

  playCloseChime() {
    this.playTone([587.33, 440.0], 0.12, 0.06);
  },

  // ------------------------------------------------------------
  // MICROPHONE AUDIO LEVEL VISUALIZER (Orb Ring Reactivity)
  // ------------------------------------------------------------
  async startMicVisualizer() {
    if (this.micStream || !navigator.mediaDevices?.getUserMedia) return;
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: {
          autoGainControl: true,
          noiseSuppression: true,
          echoCancellation: true
        }
      });
      this.micStream = stream;
      const ctx = this._ensureAudioCtx();
      if (!ctx) return;
      const source = ctx.createMediaStreamSource(stream);
      const analyser = ctx.createAnalyser();
      analyser.fftSize = 256;
      source.connect(analyser);
      this.analyser = analyser;

      const dataArray = new Uint8Array(analyser.frequencyBinCount);
      const loop = () => {
        if (!this.analyser) return;
        this.analyser.getByteFrequencyData(dataArray);
        let sum = 0;
        for (let i = 0; i < dataArray.length; i++) sum += dataArray[i];
        const avg = sum / dataArray.length;
        const scale = this.state === "listening" ? 1 + Math.min(0.32, avg / 75) : 1;
        const orb = document.getElementById("siri-orb-core");
        if (orb && this.state === "listening") {
          orb.style.transform = `scale(${scale.toFixed(3)})`;
        }
        this.levelAnimFrame = requestAnimationFrame(loop);
      };
      this.levelAnimFrame = requestAnimationFrame(loop);
    } catch {
      // Fallback gracefully to CSS pulse animation if visualizer stream isn't granted
    }
  },

  stopMicVisualizer() {
    if (this.levelAnimFrame) {
      cancelAnimationFrame(this.levelAnimFrame);
      this.levelAnimFrame = null;
    }
    if (this.micStream) {
      this.micStream.getTracks().forEach(t => t.stop());
      this.micStream = null;
    }
    this.analyser = null;
    const orb = document.getElementById("siri-orb-core");
    if (orb) orb.style.transform = "";
  },

  // ------------------------------------------------------------
  // PUBLIC CONTROLS: WAKE-WORD MODE & DIRECT SIRI ACTIVATION
  // ------------------------------------------------------------
  async toggleWakeWordMode() {
    if (!this.isSupported()) {
      showToast("Trình duyệt hiện tại không hỗ trợ nhận diện giọng nói. Hãy dùng Google Chrome, Edge hoặc Safari.", "warning");
      return;
    }

    if (this.wakeWordEnabled) {
      this.wakeWordEnabled = false;
      this.stopAll();
      showToast("Đã tắt chế độ gọi rảnh tay 'Hey Mipu / Mipu'.", "info");
    } else {
      // Ensure user is logged in to talk with AI
      if (typeof API !== "undefined" && !API.getUser()) {
        openModal("auth-modal");
        showToast("Vui lòng đăng nhập để trò chuyện bằng giọng nói với Mipu.", "warning");
        return;
      }

      this.wakeWordEnabled = true;
      this.playWakeChime();
      this.enterStandbyMode();
      showToast("🎙️ Đã bật chế độ 'Hey Mipu / Mipu'! Hãy thử nói: \"Hey Mipu, hôm nay thế nào?\"", "success");
    }
    this.syncControlsUI();
  },

  activateDirectListening() {
    if (!this.isSupported()) {
      showToast("Trình duyệt không hỗ trợ nhận diện giọng nói (Web Speech API). Hãy dùng Chrome hoặc Edge.", "warning");
      return;
    }
    if (typeof API !== "undefined" && !API.getUser()) {
      openModal("auth-modal");
      showToast("Vui lòng đăng nhập trước khi nói chuyện với AI.", "warning");
      return;
    }

    this.stopSpeaking();
    this.playWakeChime();
    this.openOverlay();
    this.enterListeningMode("");
  },

  handleOrbTap() {
    if (this.state === "speaking") {
      // Tap Siri orb while AI is speaking -> interrupt and immediately listen!
      this.stopSpeaking();
      this.playWakeChime();
      this.enterListeningMode("");
    } else if (this.state === "listening") {
      // If user already spoke something, send immediately; otherwise restart listen
      const txt = this.activeCommandText.trim();
      if (txt) {
        this.submitVoiceQuery(txt);
      } else {
        this.stopListeningOnly();
        this.closeOverlay();
      }
    } else if (this.state === "thinking") {
      if (typeof Chat !== "undefined" && Chat.isStreaming) {
        Chat.stopGenerating();
      }
      this.playWakeChime();
      this.enterListeningMode("");
    } else {
      this.playWakeChime();
      this.enterListeningMode("");
    }
  },

  toggleAutoSpeak() {
    this.autoSpeak = !this.autoSpeak;
    localStorage.setItem("nexora_voice_autospeak", String(this.autoSpeak));
    if (!this.autoSpeak) this.stopSpeaking();
    this.syncControlsUI();
    showToast(this.autoSpeak ? "🔊 Đã bật tự động đọc câu trả lời." : "🔇 Đã tắt tự động đọc câu trả lời.", "info");
  },

  toggleLiveWebSearch() {
    this.liveWebSearch = !this.liveWebSearch;
    localStorage.setItem("nexora_voice_websearch", String(this.liveWebSearch));
    this.syncControlsUI();
    showToast(
      this.liveWebSearch
        ? "🌐 Đã bật tìm thông tin Google/Internet trực tiếp cho Mipu!"
        : "🌐 Đã tắt tìm Internet trực tiếp (dùng kiến thức AI nội bộ).",
      "info"
    );
  },

  toggleContinuousFollowUp() {
    this.continuousFollowUp = !this.continuousFollowUp;
    localStorage.setItem("nexora_voice_followup", String(this.continuousFollowUp));
    this.syncControlsUI();
    showToast(
      this.continuousFollowUp
        ? "♾️ Bật hội thoại liên tục: Mipu nói xong sẽ tự nghe tiếp."
        : "🎙️ Chỉ nghe tiếp khi bạn gọi 'Hey Mipu' hoặc chạm quả cầu.",
      "info"
    );
  },

  setLanguage(langCode) {
    this.lang = langCode || "vi-VN";
    localStorage.setItem("nexora_voice_lang", this.lang);
    this.syncControlsUI();
    if (this.state === "standby" || this.state === "listening") {
      this.restartRecognitionNow();
    }
    showToast(`Đã chuyển ngôn ngữ giọng nói sang ${this.lang === "vi-VN" ? "Tiếng Việt" : "English"}.`, "info");
  },

  // ------------------------------------------------------------
  // OVERLAY & STANDBY UI STATE
  // ------------------------------------------------------------
  isOverlayOpen() {
    const el = document.getElementById("siri-voice-overlay");
    return el && !el.classList.contains("hidden");
  },

  openOverlay() {
    const el = document.getElementById("siri-voice-overlay");
    if (el) {
      el.classList.remove("hidden");
      el.classList.add("flex");
    }
    this.syncControlsUI();
    if (typeof SiriSkills !== "undefined") {
      SiriSkills.renderSuggestionsOnOverlay();
    }
    if (typeof lucide !== "undefined") lucide.createIcons();
  },

  closeOverlay() {
    this.clearTimers();
    this.stopSpeaking();
    this.stopMicVisualizer();
    this.playCloseChime();

    const el = document.getElementById("siri-voice-overlay");
    if (el) {
      el.classList.add("hidden");
      el.classList.remove("flex");
    }

    if (this.wakeWordEnabled) {
      this.enterStandbyMode();
    } else {
      this.stopRecognition();
      this.setState("idle");
    }
    this.syncControlsUI();
  },

  stopAll() {
    this.clearTimers();
    this.stopSpeaking();
    this.stopRecognition();
    this.stopMicVisualizer();
    const el = document.getElementById("siri-voice-overlay");
    if (el) {
      el.classList.add("hidden");
      el.classList.remove("flex");
    }
    this.setState("idle");
    this.syncControlsUI();
  },

  setState(newState) {
    this.state = newState;
    const orbWrapper = document.getElementById("siri-orb-wrapper");
    const statusText = document.getElementById("siri-status-label");
    const hintText = document.getElementById("siri-orb-hint");
    const micBtn = document.getElementById("btn-voice-input");

    if (orbWrapper) {
      orbWrapper.classList.remove("siri-state-listening", "siri-state-thinking", "siri-state-speaking");
      if (newState === "listening") orbWrapper.classList.add("siri-state-listening");
      if (newState === "thinking") orbWrapper.classList.add("siri-state-thinking");
      if (newState === "speaking") orbWrapper.classList.add("siri-state-speaking");
    }

    if (statusText) {
      if (newState === "listening") statusText.textContent = "Mipu đang lắng nghe chủ nhân...";
      else if (newState === "thinking") statusText.textContent = "Mipu đang suy nghĩ...";
      else if (newState === "speaking") statusText.textContent = "Mipu đang trả lời...";
      else if (newState === "standby") statusText.textContent = 'Đang chờ lệnh "Hey Mipu" hoặc "Mipu"...';
      else statusText.textContent = "Mipu sẵn sàng trò chuyện";
    }

    if (hintText) {
      if (newState === "listening") {
        hintText.textContent = this.continuousFollowUp
          ? "♾️ Đang trò chuyện liên tục — cứ nói tiếp tự nhiên (nói 'Tạm biệt' để nghỉ)"
          : "Nói câu hỏi của bạn • Chạm quả cầu để gửi ngay";
      }
      else if (newState === "thinking") hintText.textContent = "Đang kết nối Google Gemini...";
      else if (newState === "speaking") hintText.textContent = "Chạm quả cầu bất cứ lúc nào để ngắt lời & nói tiếp";
      else hintText.textContent = 'Nói "Hey Mipu" / "Mipu" hoặc chạm quả cầu để trò chuyện';
    }

    if (micBtn) {
      micBtn.classList.toggle("bg-rose-500/20", newState === "listening");
      micBtn.classList.toggle("text-rose-400", newState === "listening");
      micBtn.classList.toggle("animate-pulse", newState === "listening");
    }

    // Automatically duck online music/radio volume when Seri listens or speaks!
    if (typeof OnlineAudio !== "undefined") {
      OnlineAudio.setDucking(newState === "listening" || newState === "speaking");
    }

    this.syncControlsUI();
  },

  syncControlsUI() {
    // Header Hey Siri toggle button
    const headerBtn = document.getElementById("btn-hey-siri-toggle");
    const headerLabel = document.getElementById("btn-hey-siri-label");
    const headerDot = document.getElementById("btn-hey-siri-dot");
    if (headerBtn) {
      if (this.wakeWordEnabled) {
        headerBtn.classList.add("bg-gradient-to-r", "from-[#7C5CFC]/30", "to-[#22D3EE]/30", "border-[#22D3EE]/60", "text-cyan-200");
        headerBtn.classList.remove("bg-slate-900/60", "border-white/10", "text-slate-300");
      } else {
        headerBtn.classList.remove("bg-gradient-to-r", "from-[#7C5CFC]/30", "to-[#22D3EE]/30", "border-[#22D3EE]/60", "text-cyan-200");
        headerBtn.classList.add("bg-slate-900/60", "border-white/10", "text-slate-300");
      }
    }
    if (headerLabel) {
      headerLabel.textContent = this.wakeWordEnabled ? "Hey Mipu: BẬT" : "Hey Mipu";
    }
    if (headerDot) {
      headerDot.className = this.wakeWordEnabled
        ? "w-2 h-2 rounded-full bg-cyan-400 animate-ping"
        : "w-2 h-2 rounded-full bg-slate-500";
    }

    // Floating standby pill (visible whenever wakeWordEnabled && overlay is closed)
    const pill = document.getElementById("siri-standby-pill");
    if (pill) {
      const showPill = this.wakeWordEnabled && !this.isOverlayOpen();
      pill.classList.toggle("hidden", !showPill);
      pill.classList.toggle("flex", showPill);
    }

    // Overlay buttons
    const btnWake = document.getElementById("siri-btn-wake-toggle");
    if (btnWake) {
      btnWake.textContent = this.wakeWordEnabled ? '🎙️ "Hey Mipu": BẬT' : '🎙️ "Hey Mipu": TẮT';
      btnWake.classList.toggle("border-[#22D3EE]/60", this.wakeWordEnabled);
      btnWake.classList.toggle("text-cyan-300", this.wakeWordEnabled);
    }

    const btnSpeak = document.getElementById("siri-btn-autospeak");
    if (btnSpeak) {
      btnSpeak.textContent = this.autoSpeak ? "🔊 Tự đọc: BẬT" : "🔇 Tự đọc: TẮT";
      btnSpeak.classList.toggle("border-emerald-400/50", this.autoSpeak);
      btnSpeak.classList.toggle("text-emerald-300", this.autoSpeak);
    }

    const btnFollow = document.getElementById("siri-btn-followup");
    if (btnFollow) {
      btnFollow.textContent = this.continuousFollowUp ? "♾️ Hỏi tiếp: BẬT" : "♾️ Hỏi tiếp: TẮT";
      btnFollow.classList.toggle("border-[#7C5CFC]/60", this.continuousFollowUp);
      btnFollow.classList.toggle("text-violet-300", this.continuousFollowUp);
    }

    const btnWeb = document.getElementById("siri-btn-websearch");
    if (btnWeb) {
      btnWeb.textContent = this.liveWebSearch ? "🌐 Google Live: BẬT" : "🌐 Google Live: TẮT";
      btnWeb.classList.toggle("border-cyan-400/60", this.liveWebSearch);
      btnWeb.classList.toggle("text-cyan-300", this.liveWebSearch);
    }

    const langSelect = document.getElementById("siri-lang-select");
    if (langSelect && langSelect.value !== this.lang) {
      langSelect.value = this.lang;
    }

    const styleSelect = document.getElementById("siri-voice-style-select");
    if (styleSelect && styleSelect.value !== this.voiceStyle) {
      styleSelect.value = this.voiceStyle;
    }
  },

  updateTranscriptUI(text, isInterim = false) {
    const el = document.getElementById("siri-live-transcript");
    if (!el) return;
    if (!text) {
      el.innerHTML = `<span class="text-slate-500 italic">Ví dụ: "Hôm nay giúp tôi lên kế hoạch học Python..."</span>`;
      return;
    }
    el.innerHTML = `<span class="${isInterim ? "text-slate-300" : "text-white font-semibold"}">"${escapeHtml(text)}"</span>`;
  },

  updateResponseUI(markdownText, extraHtml = "") {
    const box = document.getElementById("siri-live-response-box");
    const content = document.getElementById("siri-live-response");
    if (!box || !content) return;
    if (!markdownText && !extraHtml) {
      box.classList.add("hidden");
      content.innerHTML = "";
      return;
    }
    box.classList.remove("hidden");
    const bodyHtml = typeof Chat !== "undefined" ? Chat.parseMarkdown(markdownText || "") : escapeHtml(markdownText || "");
    content.innerHTML = bodyHtml + (extraHtml || "");
    box.scrollTop = box.scrollHeight;
  },

  // ------------------------------------------------------------
  // SPEECH RECOGNITION ENGINE (Standby Wake-Word + Active Listening)
  // ------------------------------------------------------------
  clearTimers() {
    if (this.restartTimer) { clearTimeout(this.restartTimer); this.restartTimer = null; }
    if (this.silenceTimer) { clearTimeout(this.silenceTimer); this.silenceTimer = null; }
    if (this.noSpeechTimer) { clearTimeout(this.noSpeechTimer); this.noSpeechTimer = null; }
  },

  enterStandbyMode() {
    this.clearTimers();
    this.stopMicVisualizer();
    this.activeCommandText = "";
    this.setState("standby");
    this.startRecognition();
  },

  enterListeningMode(initialText = "", preserveResponse = false) {
    this.clearTimers();
    this.stopSpeaking();
    this.activeCommandText = initialText.trim();
    this.commandCapturedAt = Date.now();
    this.setState("listening");
    this.updateTranscriptUI(this.activeCommandText, true);
    if (!preserveResponse) this.updateResponseUI("");
    this.startMicVisualizer();
    this.startRecognition();

    // In continuous conversation mode, keep listening smoothly for up to 2 minutes between turns!
    const waitMs = this.continuousFollowUp ? 120000 : 12000;
    this.noSpeechTimer = setTimeout(() => {
      if (this.state === "listening" && !this.activeCommandText.trim()) {
        this.updateTranscriptUI("Chưa nghe thấy câu tiếp theo — chạm quả cầu hoặc gọi 'Hey Mipu' lại nhé.", true);
        if (this.wakeWordEnabled) {
          setTimeout(() => {
            if (this.state === "listening" && !this.activeCommandText.trim()) {
              this.closeOverlay();
            }
          }, 2000);
        }
      }
    }, waitMs);
  },

  stopListeningOnly() {
    this.clearTimers();
    this.stopRecognition();
    this.stopMicVisualizer();
  },

  stopRecognition() {
    if (this.recognition) {
      this.ignoreNextEnd = true;
      try {
        this.recognition.onresult = null;
        this.recognition.onerror = null;
        this.recognition.onend = null;
        this.recognition.abort();
      } catch {}
      this.recognition = null;
    }
  },

  restartRecognitionNow() {
    this.stopRecognition();
    setTimeout(() => {
      if (this.state === "standby" || this.state === "listening") {
        this.startRecognition();
      }
    }, 220);
  },

  dedupeTranscript(text) {
    if (!text) return "";
    // Remove duplicated consecutive 1-4 word phrases from mobile/Chrome interim speech recognition
    let cleaned = text.replace(/\s+/g, " ").trim();
    for (let n = 4; n >= 1; n--) {
      const rx = new RegExp(`\\b((?:\\S+\\s+){${n - 1}}\\S+)\\s+\\1\\b`, "gi");
      cleaned = cleaned.replace(rx, "$1");
    }
    return cleaned.trim();
  },

  extractWakeWord(rawText) {
    if (!rawText) return { triggered: false, command: "" };
    for (const rx of this.wakeRegexList) {
      const m = rawText.match(rx);
      if (m) {
        const idx = (m.index || 0) + m[0].length;
        const after = rawText.slice(idx).replace(/^[\s,.:;!?-]+/, "").trim();
        return { triggered: true, command: after };
      }
    }
    return { triggered: false, command: "" };
  },

  startRecognition() {
    const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SpeechRec) return;

    // Never run mic recognition while AI is thinking or speaking
    if (this.state !== "standby" && this.state !== "listening") return;

    this.stopRecognition();
    this.ignoreNextEnd = false;

    try {
      const rec = new SpeechRec();
      rec.lang = this.lang;
      rec.continuous = true;
      rec.interimResults = true;
      rec.maxAlternatives = 5;

      rec.onresult = (event) => {
        // Combine transcript from the latest recognition window (plus all top-5 alternatives in standby)
        let finalSeg = "";
        let interimSeg = "";
        const standbyAlts = [];
        for (let i = event.resultIndex; i < event.results.length; i++) {
          const res = event.results[i];
          const text = (res[0]?.transcript || "").trim();
          if (res.isFinal) finalSeg += (finalSeg ? " " : "") + text;
          else interimSeg += (interimSeg ? " " : "") + text;
          for (let j = 0; j < res.length; j++) {
            const altT = (res[j]?.transcript || "").trim();
            if (altT) standbyAlts.push(this.dedupeTranscript(altT));
          }
        }
        const combinedLatest = (finalSeg + " " + interimSeg).trim();
        if (!combinedLatest) return;

        // MODE 1: STANDBY — Listen silently for "Hey Mipu" / "Mipu" OR direct video/volume/TikTok commands
        if (this.state === "standby") {
          const cleanLatest = this.dedupeTranscript(combinedLatest);
          const candidateList = [cleanLatest, ...standbyAlts];
          // Hands-free direct media/volume control (no wake word required!)
          if (finalSeg) {
            const directHit = candidateList.find(t => this.directMediaControlRegex.test(t));
            if (directHit) {
              this.playSendChime();
              this.submitVoiceQuery(directHit);
              return;
            }
          }
          let wake = { triggered: false, command: "" };
          let matchedText = cleanLatest;
          for (const cand of candidateList) {
            const w = this.extractWakeWord(cand);
            if (w.triggered) {
              wake = w;
              matchedText = cand;
              break;
            }
          }
          if (wake.triggered) {
            if (wake.command && wake.command.length >= 2) {
              // User spoke wake word + command in one breath -> answer immediately
              this.playWakeChime();
              this.openOverlay();
              this.state = "listening";
              this.setState("listening");
              this.startMicVisualizer();
              this.activeCommandText = wake.command;
              this.updateTranscriptUI(this.activeCommandText, true);
              this.updateResponseUI("");
              this.scheduleAutoSend(1450);
            } else {
              // User called "Hey Mipu" / "Mipu" -> ALWAYS reply "Dạ, chủ nhân có yêu cầu gì ạ?" then listen!
              this.respondToWakeCall("Hey Mipu");
            }
          }
          return;
        }

        // MODE 2: ACTIVE LISTENING — Capture user's question live
        if (this.state === "listening") {
          if (this.noSpeechTimer) {
            clearTimeout(this.noSpeechTimer);
            this.noSpeechTimer = null;
          }

          // Reconstruct full spoken utterance in current session
          let fullFinal = "";
          let fullInterim = "";
          for (let i = 0; i < event.results.length; i++) {
            const t = (event.results[i][0]?.transcript || "").trim();
            if (event.results[i].isFinal) fullFinal += (fullFinal ? " " : "") + t;
            else fullInterim += (fullInterim ? " " : "") + t;
          }
          let rawCandidate = this.dedupeTranscript((fullFinal + " " + fullInterim).trim());

          // If user simply says "Hey Seri" / "Seri" while listening -> reply "Dạ, chủ nhân có yêu cầu gì ạ?"
          if (this.standaloneWakeRegex.test(rawCandidate)) {
            this.updateTranscriptUI(rawCandidate, !!fullInterim);
            if (this.silenceTimer) clearTimeout(this.silenceTimer);
            this.silenceTimer = setTimeout(() => {
              if (this.state === "listening" && !this.activeCommandText.trim()) {
                this.respondToWakeCall(rawCandidate);
              }
            }, fullInterim ? 950 : 450);
            return;
          }

          let candidate = rawCandidate;
          // Strip wake word if it's still at the front of the same recognition session
          const wakeCheck = this.extractWakeWord(candidate);
          if (wakeCheck.triggered) {
            candidate = wakeCheck.command;
          }
          candidate = this.dedupeTranscript(candidate);

          if (candidate) {
            this.activeCommandText = candidate;
            this.updateTranscriptUI(candidate, !!fullInterim);
            // Auto-send after 1.35s of silence once user finishes speaking
            this.scheduleAutoSend(fullInterim ? 1700 : 1200);
          }
        }
      };

      rec.onerror = (event) => {
        const err = event.error || "";
        if (err === "not-allowed" || err === "service-not-allowed") {
          this.wakeWordEnabled = false;
          this.stopAll();
          showToast("Trình duyệt chưa được cấp quyền Micro. Hãy bấm biểu tượng ổ khóa trên thanh địa chỉ và cho phép Microphone.", "error");
        } else if (err === "audio-capture") {
          this.wakeWordEnabled = false;
          this.stopAll();
          showToast("Không tìm thấy thiết bị Microphone trên máy của bạn.", "error");
        }
        // 'no-speech' and 'aborted' are normal in continuous wake-word mode; onend handles restart
      };

      rec.onend = () => {
        if (this.ignoreNextEnd) return;
        if (this.state === "standby" || this.state === "listening") {
          // If we already captured a question when browser ended recognition, submit it right away!
          if (this.state === "listening" && this.activeCommandText.trim()) {
            this.submitVoiceQuery(this.activeCommandText.trim());
            return;
          }
          // Otherwise silently keep background/active recognition alive
          this.restartTimer = setTimeout(() => {
            if (this.state === "standby" || this.state === "listening") {
              this.startRecognition();
            }
          }, 300);
        }
      };

      this.recognition = rec;
      rec.start();
    } catch (e) {
      console.warn("SpeechRecognition start warning:", e);
    }
  },

  scheduleAutoSend(delayMs = 1350) {
    if (this.silenceTimer) clearTimeout(this.silenceTimer);
    this.silenceTimer = setTimeout(() => {
      if (this.state === "listening" && this.activeCommandText.trim()) {
        this.submitVoiceQuery(this.activeCommandText.trim());
      }
    }, delayMs);
  },

  // ------------------------------------------------------------
  // SEND VOICE QUESTION TO NEXORA AI & SPEAK RESPONSE ALOUD
  // ------------------------------------------------------------
  async submitVoiceQuery(promptText) {
    const cleanPrompt = (promptText || "").trim();
    if (!cleanPrompt) return;

    // Graceful stop phrase to end continuous voice conversation
    if (/(?:tạm\s+biệt|thôi\s+nhé|thôi\s+nha|kết\s+thúc\s+cuộc\s+trò\s+chuyện|dừng\s+nói\s+chuyện|nghỉ\s+đi|im\s+lặng\s+đi)/i.test(cleanPrompt)) {
      this.clearTimers();
      this.stopRecognition();
      this.stopMicVisualizer();
      const byeMsg = "Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.";
      this.updateTranscriptUI(cleanPrompt, false);
      this.updateResponseUI(`🌸 ${byeMsg}`);
      if (this.autoSpeak) {
        this.speakResponse(byeMsg, () => this.closeOverlay());
      } else {
        setTimeout(() => this.closeOverlay(), 1000);
      }
      return;
    }

    this.clearTimers();
    this.stopRecognition(); // Stop mic BEFORE AI responds to prevent echo loop
    this.stopMicVisualizer();
    this.playSendChime();
    this.activeCommandText = "";
    this.setState("thinking");
    this.updateTranscriptUI(cleanPrompt, false);
    this.updateResponseUI("✨ *Đang tổng hợp câu trả lời...*");

    // 1. Check Siri Skills Engine FIRST (Device, Phone, Time, Weather, Smart Home, Music, Shortcuts)
    let promptForAI = cleanPrompt;
    let forceWebSearch = false;
    const sourcesEl = document.getElementById("siri-live-sources");
    if (sourcesEl) sourcesEl.innerHTML = "";

    if (typeof SiriSkills !== "undefined") {
      try {
        const skillRes = await SiriSkills.tryHandleCommand(cleanPrompt);
        if (skillRes && skillRes.handled) {
          this.updateResponseUI(skillRes.replyText || "", skillRes.cardHtml || "");
          // Also mirror the voice action into Chat view if user is currently on Chat
          if (typeof Chat !== "undefined" && (window.location.hash === "#/chat" || window.location.hash.startsWith("#/chat?"))) {
            const welcome = document.querySelector("#chat-messages-container .text-center");
            if (welcome) welcome.remove();
            Chat.appendUserMessage(cleanPrompt);
            Chat.appendAssistantMessage(skillRes.replyText || "");
            if (skillRes.cardHtml) {
              const lastBubble = document.querySelector("#chat-messages-container .markdown-body:last-of-type");
              if (lastBubble) lastBubble.insertAdjacentHTML("beforeend", skillRes.cardHtml);
            }
          }
          const finishSkill = () => {
            if (skillRes.pauseFollowUp) {
              // Video / music started playing -> close overlay so user enjoys full-volume video without mic echo!
              this.closeOverlay();
              if (typeof OnlineAudio !== "undefined") OnlineAudio.setDucking(false);
            } else {
              this.afterReplyComplete();
            }
          };
          if (skillRes.replyText && this.autoSpeak) {
            this.speakResponse(skillRes.replyText, finishSkill);
          } else {
            finishSkill();
          }
          return;
        }
        if (skillRes && skillRes.forwardToAI) {
          promptForAI = skillRes.forwardToAI;
        }
        if (skillRes && skillRes.forceWebSearch) {
          forceWebSearch = true;
        }
      } catch (e) {
        console.warn("SiriSkills handler error:", e);
      }
    }

    if (forceWebSearch) {
      this.updateResponseUI("🌐 *Đang tìm kiếm thông tin trực tiếp trên Google & Internet...*");
    }

    // 2. Otherwise forward to NEXORA AI (Live Google/Web Search + Gemini + RAG + AI Memory)
    if (window.location.hash !== "#/chat" && !window.location.hash.startsWith("#/chat?")) {
      window.location.hash = "#/chat";
      await new Promise(r => setTimeout(r, 350));
    }

    if (typeof Chat === "undefined" || typeof Chat.sendVoicePrompt !== "function") {
      showToast("Không tìm thấy mô-đun Chat để gửi câu hỏi.", "error");
      this.enterStandbyOrIdle();
      return;
    }

    try {
      // Real-time sentence-streaming TTS on Web: start fetching & speaking sentence #1 WHILE Gemini streams!
      const canLiveStreamTts = this.autoSpeak && this.isOverlayOpen() && (typeof API === "undefined" || !API.isStaticMode());
      let spokenOffset = 0;
      const liveAudioPromises = [];
      let livePlayRunning = false;
      let streamDone = false;
      let liveFinishResolve = null;

      const drainLiveAudio = async () => {
        if (livePlayRunning) return;
        livePlayRunning = true;
        this.ttsCancelled = false;
        while (liveAudioPromises.length > 0 || !streamDone) {
          if (this.ttsCancelled || !this.isOverlayOpen()) break;
          if (!liveAudioPromises.length) {
            await new Promise(r => setTimeout(r, 40));
            continue;
          }
          const blobPromise = liveAudioPromises.shift();
          try {
            const blob = await blobPromise;
            if (!blob || this.ttsCancelled || !this.isOverlayOpen()) continue;
            this.setState("speaking");
            const url = URL.createObjectURL(blob);
            this.currentAudioUrl = url;
            const audio = new Audio(url);
            audio.volume = typeof SiriSkills !== "undefined" ? SiriSkills.volume : 1.0;
            const curStyle = this.lang.toLowerCase().startsWith("en") ? "cute_en" : (this.voiceStyle || "cute_vi");
            const isSweetWav = (blob.type || "").includes("wav");
            if (isSweetWav) {
              audio.preservesPitch = true;
              audio.playbackRate = 1.0;
            } else if (curStyle === "cute_vi" || curStyle === "sweet_vi" || curStyle === "cute_en") {
              audio.preservesPitch = false;
              audio.mozPreservesPitch = false;
              audio.webkitPreservesPitch = false;
              audio.playbackRate = 1.045;
            } else {
              audio.preservesPitch = true;
              audio.playbackRate = 1.0;
            }
            this.currentAudio = audio;
            await new Promise((resolve) => {
              audio.onended = resolve;
              audio.onerror = resolve;
              audio.play().catch(resolve);
            });
            URL.revokeObjectURL(url);
            this.currentAudioUrl = null;
            this.currentAudio = null;
          } catch {}
        }
        livePlayRunning = false;
        if (liveFinishResolve) liveFinishResolve();
      };

      const feedLiveTts = (rawAcc, isFinal = false) => {
        if (!canLiveStreamTts || this.ttsCancelled) return;
        const cleaned = this.cleanMarkdownForSpeech(rawAcc);
        if (cleaned.length <= spokenOffset) return;
        let tail = cleaned.slice(spokenOffset);
        while (tail.length) {
          const m = tail.match(/^([\s\S]*?[.!?\n])(?:\s+|$)/);
          if (m && m[1].trim().length >= 12) {
            const seg = m[1].trim();
            spokenOffset += m[0].length;
            tail = cleaned.slice(spokenOffset);
            liveAudioPromises.push(this._fetchNeuralAudioBlob(seg).catch(() => null));
            drainLiveAudio();
          } else if (isFinal) {
            const seg = tail.trim();
            spokenOffset = cleaned.length;
            tail = "";
            if (seg) {
              liveAudioPromises.push(this._fetchNeuralAudioBlob(seg).catch(() => null));
              drainLiveAudio();
            }
          } else {
            break;
          }
        }
      };

      const fullResponse = await Chat.sendVoicePrompt(promptForAI, {
        skipSiriSkills: true,
        forceWebSearch: forceWebSearch || (this.liveWebSearch && /(tin tức|giá |hôm nay|mới nhất|tỷ giá|ai là|bóng đá|google|tìm kiếm|hiện tại|bao nhiêu)/i.test(promptForAI)),
        onCitations: (citations) => {
          const sEl = document.getElementById("siri-live-sources");
          if (sEl && citations?.length) {
            const webCits = citations.filter(c => c.url);
            if (webCits.length) {
              sEl.innerHTML = `<div class="flex flex-wrap gap-1.5 mb-2">${webCits.slice(0, 4).map(c => `
                <a href="${escapeHtml(c.url)}" target="_blank" rel="noopener noreferrer" title="${escapeHtml(c.title || c.document_name)}" class="px-2 py-0.5 rounded-full bg-cyan-500/15 hover:bg-cyan-500/30 border border-cyan-400/40 text-[10px] font-semibold text-cyan-200 transition-colors">
                  🌐 ${escapeHtml(c.document_name || "Web")}
                </a>
              `).join("")}</div>`;
            }
          }
        },
        onChunk: (accText) => {
          if (this.isOverlayOpen()) {
            this.updateResponseUI(accText);
            feedLiveTts(accText, false);
          }
        }
      });

      if (canLiveStreamTts && fullResponse && this.isOverlayOpen()) {
        feedLiveTts(fullResponse, true);
        streamDone = true;
        if (livePlayRunning || liveAudioPromises.length > 0) {
          await new Promise(resolve => { liveFinishResolve = resolve; drainLiveAudio(); });
        }
        this.afterReplyComplete();
      } else if (fullResponse && this.autoSpeak && this.isOverlayOpen()) {
        this.speakResponse(fullResponse, () => {
          this.afterReplyComplete();
        });
      } else {
        this.afterReplyComplete();
      }
    } catch (e) {
      console.error("Voice query failed:", e);
      this.updateResponseUI(`⚠️ Lỗi kết nối AI: ${e.message || "Không xác định"}`);
      setTimeout(() => this.afterReplyComplete(), 2000);
    }
  },

  afterReplyComplete() {
    if (!this.isOverlayOpen()) {
      this.enterStandbyOrIdle();
      return;
    }
    if (this.continuousFollowUp) {
      // Keep last response visible on screen and immediately listen for next turn!
      setTimeout(() => {
        if (this.isOverlayOpen() && this.state !== "listening") {
          this.enterListeningMode("", true);
        }
      }, 220);
    } else if (this.wakeWordEnabled) {
      this.closeOverlay();
    } else {
      this.setState("idle");
    }
  },

  enterStandbyOrIdle() {
    if (this.wakeWordEnabled) {
      this.enterStandbyMode();
    } else {
      this.setState("idle");
    }
  },

  // ------------------------------------------------------------
  // NATURAL SENTENCE-CHUNKED TEXT-TO-SPEECH (Anti-Cutoff Engine)
  // ------------------------------------------------------------
  cleanMarkdownForSpeech(md) {
    if (!md) return "";
    return md
      .replace(/```[\s\S]*?```/g, ". Tôi đã hiển thị đoạn mã chi tiết trên màn hình. ")
      .replace(/`([^`]+)`/g, "$1")
      .replace(/!\[[^\]]*\]\([^)]*\)/g, "")
      .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
      .replace(/^\s{0,3}#{1,6}\s+/gm, "")
      .replace(/^\s*[-*+]\s+/gm, "• ")
      .replace(/\*\*([^*]+)\*\*/g, "$1")
      .replace(/\*([^*]+)\*/g, "$1")
      .replace(/__([^_]+)__/g, "$1")
      .replace(/[_~>|]/g, " ")
      .replace(/https?:\/\/\S+/g, "")
      .replace(/\$\$?[^$]+\$\$?/g, " công thức trên màn hình ")
      .replace(/\s+/g, " ")
      .trim();
  },

  splitIntoSpeechChunks(text, maxLen = 190) {
    if (!text) return [];
    const sentences = text.split(/(?<=[.!?:;\n])\s+/).filter(Boolean);
    const chunks = [];
    let buf = "";
    for (const s of sentences) {
      if ((buf + " " + s).trim().length <= maxLen) {
        buf = (buf ? buf + " " : "") + s;
      } else {
        if (buf) chunks.push(buf);
        if (s.length <= maxLen) {
          buf = s;
        } else {
          // Hard split very long run-on sentences at word boundaries
          const words = s.split(" ");
          let sub = "";
          for (const w of words) {
            if ((sub + " " + w).trim().length > maxLen) {
              if (sub) chunks.push(sub);
              sub = w;
            } else {
              sub = (sub ? sub + " " : "") + w;
            }
          }
          buf = sub;
        }
      }
    }
    if (buf) chunks.push(buf);
    return chunks;
  },

  async _fetchNeuralAudioBlob(textChunk) {
    const activeStyle = this.lang.toLowerCase().startsWith("en") ? "cute_en" : (this.voiceStyle || "cute_vi");
    const res = await fetch("/api/siri/tts", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        text: textChunk,
        style: activeStyle,
        lang: this.lang
      })
    });
    if (!res.ok) throw new Error("Neural TTS unavailable");
    return await res.blob();
  },

  async speakResponse(markdownText, onFinished = null) {
    this.stopSpeaking();
    const cleaned = this.cleanMarkdownForSpeech(markdownText);
    if (!cleaned) {
      if (onFinished) onFinished();
      return;
    }

    const chunks = this.splitIntoSpeechChunks(cleaned, 240);
    if (!chunks.length) {
      if (onFinished) onFinished();
      return;
    }

    this.ttsCancelled = false;
    this.ttsQueue = [...chunks];
    this.setState("speaking");

    // 1. Try High-Quality Cute Female Neural Voice (/api/siri/tts -> vi-VN-HoaiMyNeural) with pipelined pre-fetching
    const canUseBackend = typeof API === "undefined" || !API.isStaticMode();
    if (canUseBackend) {
      try {
        let nextPromise = this._fetchNeuralAudioBlob(chunks[0]);
        for (let i = 0; i < chunks.length; i++) {
          if (this.ttsCancelled) return;
          const blob = await nextPromise;
          if (this.ttsCancelled) return;

          // Pre-fetch the next sentence while current sentence plays!
          if (i + 1 < chunks.length) {
            nextPromise = this._fetchNeuralAudioBlob(chunks[i + 1]).catch(() => null);
          }

          const url = URL.createObjectURL(blob);
          this.currentAudioUrl = url;
          const audio = new Audio(url);
          audio.volume = typeof SiriSkills !== "undefined" ? SiriSkills.volume : 1.0;

          // Pure 1.0x for Gemini Sweet HD WAV; soft sweet lift for Google MP3 fallback
          const curStyle = this.lang.toLowerCase().startsWith("en") ? "cute_en" : (this.voiceStyle || "cute_vi");
          const isSweetWav = (blob.type || "").includes("wav");
          if (isSweetWav) {
            audio.preservesPitch = true;
            audio.playbackRate = 1.0;
          } else if (curStyle === "cute_vi" || curStyle === "sweet_vi" || curStyle === "cute_en") {
            audio.preservesPitch = false;
            audio.mozPreservesPitch = false;
            audio.webkitPreservesPitch = false;
            audio.playbackRate = 1.045;
          } else {
            audio.preservesPitch = true;
            audio.playbackRate = 1.0;
          }
          this.currentAudio = audio;

          await new Promise((resolve) => {
            audio.onended = resolve;
            audio.onerror = resolve;
            audio.play().catch(resolve);
          });

          URL.revokeObjectURL(url);
          this.currentAudioUrl = null;
          this.currentAudio = null;
        }
        if (!this.ttsCancelled && onFinished) onFinished();
        return;
      } catch (err) {
        console.warn("Neural female TTS fallback to browser TTS:", err);
        if (this.ttsCancelled) return;
      }
    }

    // 2. Fallback: Browser SpeechSynthesis tuned strictly for cute female voice (high pitch, no male voices)
    if (!("speechSynthesis" in window)) {
      if (onFinished) onFinished();
      return;
    }

    const voice = this.pickBestVoice(this.lang);
    this.ttsKeepAliveTimer = setInterval(() => {
      if (window.speechSynthesis.speaking && !window.speechSynthesis.paused) {
        window.speechSynthesis.pause();
        window.speechSynthesis.resume();
      }
    }, 10000);

    const speakNext = () => {
      if (this.ttsCancelled || !this.ttsQueue.length) {
        this._clearTtsTimer();
        if (!this.ttsCancelled && onFinished) onFinished();
        return;
      }
      const sentence = this.ttsQueue.shift();
      const utter = new SpeechSynthesisUtterance(sentence);
      utter.lang = this.lang;
      utter.rate = 1.06;
      utter.pitch = this.voiceStyle === "sweet_vi" ? 1.15 : 1.32;
      utter.volume = typeof SiriSkills !== "undefined" ? SiriSkills.volume : 1.0;
      if (voice) utter.voice = voice;

      utter.onend = () => speakNext();
      utter.onerror = () => speakNext();
      window.speechSynthesis.speak(utter);
    };

    speakNext();
  },

  _clearTtsTimer() {
    if (this.ttsKeepAliveTimer) {
      clearInterval(this.ttsKeepAliveTimer);
      this.ttsKeepAliveTimer = null;
    }
  },

  stopSpeaking() {
    this.ttsCancelled = true;
    this.ttsQueue = [];
    this._clearTtsTimer();
    if (this.currentAudio) {
      try {
        this.currentAudio.pause();
        this.currentAudio.src = "";
      } catch {}
      this.currentAudio = null;
    }
    if (this.currentAudioUrl) {
      try { URL.revokeObjectURL(this.currentAudioUrl); } catch {}
      this.currentAudioUrl = null;
    }
    if ("speechSynthesis" in window) {
      try { window.speechSynthesis.cancel(); } catch {}
    }
  }
};

document.addEventListener("DOMContentLoaded", () => VoiceAssistant.init());
