// ============================================================
// NEXORA AI - Online Audio & Live Radio Streaming Engine
// Supports:
//  1. Live HTTPS Online Radio & 24/7 Music Streams (Vietnam, Lofi, Pop, Piano, Jazz, K-Pop)
//  2. Live YouTube Song Streaming directly inside the floating mini-player
//  3. Custom Online Audio Stream URLs (.mp3 / .aac / Icecast / Shoutcast)
//  4. Auto-Ducking when Seri listens or speaks!
// ============================================================

const OnlineAudio = {
  audioEl: null,
  mode: "idle", // 'idle' | 'radio' | 'youtube' | 'url'
  isPlaying: false,
  isDucked: false,
  volume: 0.85,
  currentCategory: "lofi",
  stations: [],
  currentIndex: 0,
  currentMeta: {
    title: "Chưa phát âm thanh",
    subtitle: "Chọn kênh Radio hoặc tìm bài hát trực tuyến",
    badge: "LIVE",
    url: "",
    watchUrl: ""
  },
  youtubeTracks: [],
  ytPlayer: null,
  ytApiReady: false,
  ytExpanded: false,
  ytErrorRetries: 0,

  init() {
    this.audioEl = document.getElementById("nexora-global-audio");
    if (!this.audioEl) {
      this.audioEl = document.createElement("audio");
      this.audioEl.id = "nexora-global-audio";
      this.audioEl.preload = "none";
      document.body.appendChild(this.audioEl);
    }

    this.volume = typeof SiriSkills !== "undefined" ? SiriSkills.volume : 0.85;
    this.audioEl.volume = this.volume;

    this.audioEl.addEventListener("playing", () => {
      this.isPlaying = true;
      this.renderDock();
      this.renderHubStatus();
    });
    this.audioEl.addEventListener("pause", () => {
      if (this.mode === "radio" || this.mode === "url") {
        this.isPlaying = false;
        this.renderDock();
        this.renderHubStatus();
      }
    });
    this.audioEl.addEventListener("error", () => {
      if (this.mode === "radio" && this.stations.length > 1) {
        showToast("Kênh hiện tại đang bận, tự động chuyển sang kênh tiếp theo...", "info");
        this.next();
      } else if (this.mode === "url") {
        showToast("Không phát được đường dẫn âm thanh này (hãy kiểm tra link MP3/AAC HTTPS).", "error");
        this.isPlaying = false;
        this.renderDock();
      }
    });

    // Load YouTube IFrame API hook for full playback permissions & auto-recovery
    if (window.YT && window.YT.Player) {
      this.ytApiReady = true;
    } else {
      const prevReady = window.onYouTubeIframeAPIReady;
      window.onYouTubeIframeAPIReady = () => {
        this.ytApiReady = true;
        if (typeof prevReady === "function") prevReady();
      };
    }

    // Defer initial radio station preload to browser idle time so page load stays super fast
    if (typeof requestIdleCallback === "function") {
      requestIdleCallback(() => this.loadCategory("lofi", true), { timeout: 3500 });
    } else {
      setTimeout(() => this.loadCategory("lofi", true), 2000);
    }
  },

  async loadCategory(category = "lofi", silent = false) {
    this.currentCategory = category;
    this.highlightCategoryTab(category);
    const listEl = document.getElementById("online-audio-stations-list");
    if (listEl && !silent) {
      listEl.innerHTML = `<div class="col-span-full text-center py-6 text-xs text-cyan-300 animate-pulse">🌐 Đang tải danh sách kênh phát trực tuyến...</div>`;
    }

    try {
      const res = await fetch(`/api/siri/audio/stations?category=${encodeURIComponent(category)}`);
      const data = await res.json();
      if (data.success && Array.isArray(data.stations)) {
        this.stations = data.stations;
        this.renderStationsList();
        return this.stations;
      }
    } catch (e) {
      if (!silent) showToast("Không tải được danh sách kênh trực tuyến.", "error");
    }
    return this.stations;
  },

  async searchStationsOrSongs(queryOverride = null) {
    const input = document.getElementById("online-audio-search-input");
    const q = (queryOverride !== null ? queryOverride : input?.value || "").trim();
    if (!q) {
      showToast("Nhập tên bài hát, ca sĩ, thể loại hoặc dán link MP3/Radio.", "warning");
      return;
    }

    // Direct online audio URL pasted by user
    if (/^https?:\/\//i.test(q)) {
      this.playDirectUrl(q, "Luồng âm thanh trực tuyến");
      return;
    }

    const ytBox = document.getElementById("online-audio-youtube-results");
    if (ytBox) {
      ytBox.classList.remove("hidden");
      ytBox.innerHTML = `<div class="text-xs text-cyan-300 animate-pulse py-3">🎵 Đang tìm bài hát & kênh trực tuyến cho "${escapeHtml(q)}"...</div>`;
    }

    // Run YouTube song search & Live Radio station search in parallel
    const [ytData, radioData] = await Promise.all([
      fetch(`/api/siri/audio/youtube?q=${encodeURIComponent(q)}`).then(r => r.json()).catch(() => ({ tracks: [] })),
      fetch(`/api/siri/audio/stations?q=${encodeURIComponent(q)}`).then(r => r.json()).catch(() => ({ stations: [] }))
    ]);

    if (radioData.stations?.length) {
      this.stations = radioData.stations;
      this.renderStationsList();
    }

    this.youtubeTracks = ytData.tracks || [];
    if (ytBox) {
      if (!this.youtubeTracks.length) {
        ytBox.innerHTML = `<div class="text-xs text-slate-400 py-2">Không tìm thấy bài hát YouTube khớp từ khóa.</div>`;
      } else {
        ytBox.innerHTML = `
          <div class="text-[11px] font-bold text-pink-300 mb-2 flex items-center justify-between">
            <span>🎬 Bài hát trực tuyến tìm được (${this.youtubeTracks.length})</span>
            <button type="button" onclick="document.getElementById('online-audio-youtube-results')?.classList.add('hidden')" class="text-slate-400 hover:text-white">Ẩn</button>
          </div>
          <div class="grid grid-cols-1 sm:grid-cols-2 gap-2">
            ${this.youtubeTracks.map((t, idx) => `
              <button type="button" onclick="OnlineAudio.playYouTubeTrack(${idx})" class="flex items-center gap-2.5 p-2 rounded-xl bg-slate-900/90 hover:bg-[#7C5CFC]/25 border border-white/10 hover:border-pink-400/50 text-left transition-all">
                <img src="${escapeHtml(t.thumbnail)}" alt="" class="w-12 h-9 rounded-lg object-cover flex-shrink-0">
                <div class="min-w-0 flex-1">
                  <div class="text-xs font-semibold text-white truncate">${escapeHtml(t.title)}</div>
                  <div class="text-[10px] text-pink-300">▶️ Phát trực tuyến ngay</div>
                </div>
              </button>
            `).join("")}
          </div>
        `;
      }
    }
    return { tracks: this.youtubeTracks, stations: radioData.stations || [] };
  },

  async playCategoryVoice(category = "lofi") {
    const stations = await this.loadCategory(category, true);
    if (stations && stations.length) {
      this.playStation(0);
      return stations[0];
    }
    return null;
  },

  async playSongByVoice(songQuery, expandVideo = false) {
    try {
      const res = await fetch(`/api/siri/audio/youtube?q=${encodeURIComponent(songQuery)}`);
      const data = await res.json();
      if (data.success && data.tracks?.length) {
        this.youtubeTracks = data.tracks;
        this.ytErrorRetries = 0;
        this.ytExpanded = !!expandVideo;
        this.playYouTubeTrack(0);
        return data.tracks[0];
      }
    } catch {}
    return null;
  },

  playStation(index) {
    const st = this.stations[index];
    if (!st) return;

    this._stopYouTubeEmbed();
    this.mode = "radio";
    this.currentIndex = index;
    this.currentMeta = {
      title: st.name,
      subtitle: `${st.country} • ${st.codec} ${st.bitrate || 128}kbps`,
      badge: "LIVE RADIO",
      url: st.url,
      watchUrl: ""
    };

    if (typeof SiriSkills !== "undefined") SiriSkills.pauseMusic(true);

    this.audioEl.src = st.url;
    this.audioEl.volume = this.isDucked ? this.volume * 0.15 : this.volume;
    this.isPlaying = true;
    this.renderDock();
    this.renderStationsList();
    this.renderHubStatus();

    this.audioEl.play().catch(() => {
      showToast("Bấm nút ▶️ trên thanh phát nhạc để bắt đầu phát âm thanh.", "info");
    });
  },

  playDirectUrl(url, title = "Âm thanh trực tuyến") {
    this._stopYouTubeEmbed();
    this.mode = "url";
    this.currentMeta = {
      title,
      subtitle: url.slice(0, 60),
      badge: "ONLINE STREAM",
      url,
      watchUrl: url
    };
    if (typeof SiriSkills !== "undefined") SiriSkills.pauseMusic(true);

    this.audioEl.src = url;
    this.audioEl.volume = this.isDucked ? this.volume * 0.15 : this.volume;
    this.isPlaying = true;
    this.renderDock();
    this.renderHubStatus();
    this.audioEl.play().catch(() => {
      showToast("Bấm ▶️ trên thanh phát nhạc để bắt đầu phát.", "info");
    });
  },

  _buildSafeYouTubeEmbedUrl(videoId) {
    const origin = (window.location.origin && window.location.origin.startsWith("http"))
      ? `&origin=${encodeURIComponent(window.location.origin)}`
      : "";
    return `https://www.youtube.com/embed/${videoId}?autoplay=1&enablejsapi=1&playsinline=1&rel=0&modestbranding=1${origin}`;
  },

  playYouTubeTrack(index) {
    const tr = this.youtubeTracks[index];
    if (!tr) return;

    // Stop HTML5 radio stream
    if (this.audioEl) {
      this.audioEl.pause();
      this.audioEl.src = "";
    }
    if (typeof SiriSkills !== "undefined") SiriSkills.pauseMusic(true);

    this.mode = "youtube";
    this.currentIndex = index;
    this.isPlaying = true;
    const safeEmbedUrl = this._buildSafeYouTubeEmbedUrl(tr.videoId);
    this.currentMeta = {
      title: tr.title,
      subtitle: "YouTube Video Player • Đã bật quyền phát trực tiếp",
      badge: "YOUTUBE",
      url: safeEmbedUrl,
      watchUrl: tr.watchUrl,
      videoId: tr.videoId
    };

    const ytFrameWrap = document.getElementById("nexora-audio-yt-wrap");
    if (ytFrameWrap) {
      ytFrameWrap.classList.remove("hidden");
      this._applyVideoSizeUI();
    }

    // Always create the <iframe> WITH full allow + referrerpolicy attributes from millisecond 0
    // (Chrome/Edge evaluate iframe `allow` at creation time — setting it later in onReady is too late!),
    // then attach the official YT.Player API controller to that existing iframe.
    if (this.ytPlayer && typeof this.ytPlayer.loadVideoById === "function" && document.getElementById("nexora-audio-yt-iframe")) {
      try {
        this.ytPlayer.loadVideoById(tr.videoId);
        this.ytPlayer.setVolume(Math.round((this.isDucked ? this.volume * 0.15 : this.volume) * 100));
        this.ytPlayer.playVideo();
      } catch {
        this._mountAndBindYouTubeIframe(safeEmbedUrl);
      }
    } else {
      this._mountAndBindYouTubeIframe(safeEmbedUrl);
    }

    this.renderDock();
    this.renderHubStatus();
  },

  _mountAndBindYouTubeIframe(embedUrl) {
    if (this.ytPlayer) {
      try { this.ytPlayer.destroy(); } catch {}
      this.ytPlayer = null;
    }
    const container = document.getElementById("nexora-audio-yt-container");
    if (!container) return;
    container.innerHTML = `
      <iframe
        id="nexora-audio-yt-iframe"
        src="${embedUrl}"
        class="w-full h-full border-0"
        title="NEXORA YouTube Player"
        referrerpolicy="strict-origin-when-cross-origin"
        allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share; fullscreen"
        allowfullscreen
      ></iframe>
    `;

    // Bind official YT.Player API to the existing iframe (works whether API is ready now or loads shortly after)
    const bindController = () => {
      const iframeEl = document.getElementById("nexora-audio-yt-iframe");
      if (!iframeEl || !(window.YT && window.YT.Player)) return;
      try {
        this.ytPlayer = new window.YT.Player("nexora-audio-yt-iframe", {
          events: {
            onReady: (ev) => {
              ev.target.setVolume(Math.round((this.isDucked ? this.volume * 0.15 : this.volume) * 100));
              ev.target.playVideo();
            },
            onStateChange: (ev) => {
              if (ev.data === window.YT.PlayerState.PLAYING) {
                this.isPlaying = true;
                this.ytErrorRetries = 0;
                this.renderDock();
                this.renderHubStatus();
              } else if (ev.data === window.YT.PlayerState.PAUSED) {
                this.isPlaying = false;
                this.renderDock();
                this.renderHubStatus();
              } else if (ev.data === window.YT.PlayerState.ENDED) {
                this.next();
              }
            },
            onError: (ev) => {
              console.warn("YouTube Player error code:", ev.data);
              if (this.ytErrorRetries < Math.min(4, this.youtubeTracks.length - 1)) {
                this.ytErrorRetries += 1;
                showToast("Video này chủ kênh chặn nhúng, tự động chuyển sang bản phát được trên YouTube...", "info");
                this.next();
              } else {
                showToast("Kênh YouTube chặn nhúng video này — bấm nút 'YT ↗' trên thanh phát để xem trực tiếp!", "warning");
              }
            }
          }
        });
      } catch (e) {
        console.warn("YT.Player bind fallback to native iframe:", e);
      }
    };

    if (window.YT && window.YT.Player) {
      bindController();
    } else {
      const prevReady = window.onYouTubeIframeAPIReady;
      window.onYouTubeIframeAPIReady = () => {
        this.ytApiReady = true;
        if (typeof prevReady === "function") prevReady();
        bindController();
      };
    }
  },

  toggleVideoExpand() {
    this.ytExpanded = !this.ytExpanded;
    this._applyVideoSizeUI();
  },

  _applyVideoSizeUI() {
    const dock = document.getElementById("nexora-audio-dock");
    const wrap = document.getElementById("nexora-audio-yt-wrap");
    const btn = document.getElementById("nexora-dock-expand-btn");
    if (dock) {
      dock.classList.toggle("max-w-3xl", this.ytExpanded);
      dock.classList.toggle("max-w-lg", !this.ytExpanded);
    }
    if (wrap) {
      wrap.classList.toggle("max-h-[55vh]", this.ytExpanded);
      wrap.classList.toggle("max-h-48", !this.ytExpanded);
    }
    if (btn) {
      btn.textContent = this.ytExpanded ? "🔽" : "🎬";
      btn.title = this.ytExpanded ? "Thu nhỏ video" : "Phóng to video YouTube";
    }
  },

  _stopYouTubeEmbed() {
    if (this.ytPlayer) {
      try {
        this.ytPlayer.stopVideo();
        this.ytPlayer.destroy();
      } catch {}
      this.ytPlayer = null;
    }
    const container = document.getElementById("nexora-audio-yt-container");
    if (container) container.innerHTML = "";
    const ytFrameWrap = document.getElementById("nexora-audio-yt-wrap");
    if (ytFrameWrap) ytFrameWrap.classList.add("hidden");
  },

  togglePlayPause() {
    if (this.mode === "youtube") {
      if (this.ytPlayer && typeof this.ytPlayer.playVideo === "function") {
        if (this.isPlaying) {
          this.ytPlayer.pauseVideo();
          this.isPlaying = false;
        } else {
          this.ytPlayer.playVideo();
          this.isPlaying = true;
        }
      } else if (this.isPlaying) {
        this._stopYouTubeEmbed();
        this.isPlaying = false;
      } else if (this.currentMeta.videoId) {
        this.playYouTubeTrack(this.currentIndex);
      }
      this.renderDock();
      this.renderHubStatus();
      return;
    }

    if (this.mode === "radio" || this.mode === "url") {
      if (this.isPlaying) {
        this.audioEl.pause();
        this.isPlaying = false;
      } else {
        this.audioEl.play().catch(() => {});
        this.isPlaying = true;
      }
      this.renderDock();
      this.renderHubStatus();
      return;
    }

    // Nothing playing yet -> start first live station!
    if (this.stations.length) {
      this.playStation(0);
    } else {
      this.playCategoryVoice("lofi");
    }
  },

  pause() {
    if (this.mode === "youtube") {
      if (this.ytPlayer && typeof this.ytPlayer.pauseVideo === "function") {
        try { this.ytPlayer.pauseVideo(); } catch {}
      } else {
        this._stopYouTubeEmbed();
      }
    } else if (this.audioEl) {
      this.audioEl.pause();
    }
    this.isPlaying = false;
    this.renderDock();
    this.renderHubStatus();
  },

  stopAndHideDock() {
    if (this.mode === "youtube") {
      this._stopYouTubeEmbed();
    } else if (this.audioEl) {
      this.audioEl.pause();
      this.audioEl.src = "";
    }
    this.isPlaying = false;
    this.ytExpanded = false;
    this._applyVideoSizeUI();
    this.mode = "idle";
    const dock = document.getElementById("nexora-audio-dock");
    if (dock) {
      dock.classList.add("hidden");
      dock.classList.remove("flex");
    }
    this.renderHubStatus();
  },

  next() {
    if (this.mode === "youtube" && this.youtubeTracks.length > 1) {
      this.playYouTubeTrack((this.currentIndex + 1) % this.youtubeTracks.length);
      return this.youtubeTracks[this.currentIndex];
    }
    if (this.stations.length) {
      this.playStation((this.currentIndex + 1) % this.stations.length);
      return this.stations[this.currentIndex];
    }
    return null;
  },

  prev() {
    if (this.mode === "youtube" && this.youtubeTracks.length > 1) {
      const len = this.youtubeTracks.length;
      this.playYouTubeTrack((this.currentIndex - 1 + len) % len);
      return this.youtubeTracks[this.currentIndex];
    }
    if (this.stations.length) {
      const len = this.stations.length;
      this.playStation((this.currentIndex - 1 + len) % len);
      return this.stations[this.currentIndex];
    }
    return null;
  },

  setVolume(val) {
    this.volume = Math.max(0, Math.min(1, val));
    const effective = this.isDucked ? this.volume * 0.15 : this.volume;
    if (this.audioEl) {
      this.audioEl.volume = effective;
      this.audioEl.muted = this.volume === 0;
    }
    if (this.ytPlayer && typeof this.ytPlayer.setVolume === "function") {
      try {
        if (this.volume === 0 && typeof this.ytPlayer.mute === "function") {
          this.ytPlayer.mute();
        } else {
          if (typeof this.ytPlayer.unMute === "function") this.ytPlayer.unMute();
          this.ytPlayer.setVolume(Math.round(effective * 100));
        }
      } catch {}
    }
    const slider = document.getElementById("nexora-dock-volume");
    if (slider) slider.value = Math.round(this.volume * 100);
  },

  // Smoothly lower live audio/YouTube volume while Seri listens or talks so voice stays crystal-clear!
  setDucking(duck) {
    this.isDucked = !!duck;
    const effective = this.isDucked ? Math.max(0.05, this.volume * 0.14) : this.volume;
    if (this.audioEl && this.isPlaying) {
      this.audioEl.volume = effective;
    }
    if (this.ytPlayer && typeof this.ytPlayer.setVolume === "function" && this.mode === "youtube") {
      try { this.ytPlayer.setVolume(Math.round(effective * 100)); } catch {}
    }
  },

  highlightCategoryTab(cat) {
    document.querySelectorAll(".online-audio-cat-btn").forEach(btn => {
      const active = btn.dataset.cat === cat;
      btn.classList.toggle("bg-gradient-to-r", active);
      btn.classList.toggle("from-[#7C5CFC]", active);
      btn.classList.toggle("to-[#22D3EE]", active);
      btn.classList.toggle("text-white", active);
      btn.classList.toggle("bg-slate-900/80", !active);
      btn.classList.toggle("text-slate-300", !active);
    });
  },

  renderStationsList() {
    const listEl = document.getElementById("online-audio-stations-list");
    if (!listEl) return;
    if (!this.stations.length) {
      listEl.innerHTML = `<div class="col-span-full text-center py-4 text-xs text-slate-500">Không có kênh phát nào trong mục này.</div>`;
      return;
    }
    listEl.innerHTML = this.stations.map((st, idx) => {
      const isActive = this.mode === "radio" && this.currentMeta.url === st.url && this.isPlaying;
      return `
        <button type="button" onclick="OnlineAudio.playStation(${idx})" class="p-3 rounded-2xl text-left border transition-all flex items-center justify-between gap-2.5 ${
          isActive
            ? "bg-gradient-to-r from-[#7C5CFC]/25 to-[#22D3EE]/20 border-[#22D3EE]/60 shadow-lg"
            : "bg-slate-900/75 hover:bg-slate-800/90 border-white/10 hover:border-[#7C5CFC]/40"
        }">
          <div class="min-w-0 flex-1">
            <div class="text-xs font-bold text-white truncate flex items-center gap-1.5">
              ${isActive ? '<span class="w-2 h-2 rounded-full bg-emerald-400 animate-ping flex-shrink-0"></span>' : '<span>📻</span>'}
              <span class="truncate">${escapeHtml(st.name)}</span>
            </div>
            <div class="text-[10px] text-slate-400 truncate mt-0.5">${escapeHtml(st.country)} • ${escapeHtml(st.codec)} ${st.bitrate || 128}kbps</div>
          </div>
          <span class="px-2 py-1 rounded-lg text-[10px] font-bold flex-shrink-0 ${isActive ? "bg-emerald-500/20 text-emerald-300" : "bg-slate-800 text-cyan-300"}">
            ${isActive ? "ĐANG PHÁT" : "▶️ PHÁT"}
          </span>
        </button>
      `;
    }).join("");
  },

  renderHubStatus() {
    const musEl = document.getElementById("siri-hub-music-status");
    if (!musEl) return;
    musEl.innerHTML = `
      <div class="flex items-center justify-between gap-2">
        <div class="min-w-0">
          <div class="text-xs font-bold text-white truncate">${this.isPlaying ? "🔴" : "⏸️"} ${escapeHtml(this.currentMeta.title)}</div>
          <div class="text-[11px] text-cyan-300 truncate">${escapeHtml(this.currentMeta.subtitle)}</div>
        </div>
        <span class="px-2 py-0.5 rounded-full text-[9px] font-mono font-bold ${this.isPlaying ? "bg-rose-500/20 text-rose-300 border border-rose-400/40" : "bg-slate-800 text-slate-400"}">
          ${this.isPlaying ? escapeHtml(this.currentMeta.badge) : "TẠM DỪNG"}
        </span>
      </div>
    `;
  },

  renderDock() {
    const dock = document.getElementById("nexora-audio-dock");
    if (!dock) return;
    if (this.mode === "idle") {
      dock.classList.add("hidden");
      dock.classList.remove("flex");
      return;
    }
    dock.classList.remove("hidden");
    dock.classList.add("flex");

    const titleEl = document.getElementById("nexora-dock-title");
    const subEl = document.getElementById("nexora-dock-subtitle");
    const badgeEl = document.getElementById("nexora-dock-badge");
    const playBtn = document.getElementById("nexora-dock-play-btn");
    const eqEl = document.getElementById("nexora-dock-eq");
    const expandBtn = document.getElementById("nexora-dock-expand-btn");
    const ytOpenLink = document.getElementById("nexora-dock-yt-link");

    if (titleEl) titleEl.textContent = this.currentMeta.title;
    if (subEl) subEl.textContent = this.currentMeta.subtitle;
    if (badgeEl) badgeEl.textContent = this.currentMeta.badge;
    if (playBtn) playBtn.textContent = this.isPlaying ? "⏸️" : "▶️";
    if (eqEl) eqEl.classList.toggle("opacity-30", !this.isPlaying);
    if (expandBtn) expandBtn.classList.toggle("hidden", this.mode !== "youtube");
    if (ytOpenLink) {
      ytOpenLink.classList.toggle("hidden", this.mode !== "youtube" || !this.currentMeta.watchUrl);
      if (this.currentMeta.watchUrl) ytOpenLink.href = this.currentMeta.watchUrl;
    }
  }
};

document.addEventListener("DOMContentLoaded", () => OnlineAudio.init());
