package com.tarkovdrops.auto.webview

/**
 * Ultra-lightweight JavaScript automation payloads for Twitch Desktop WebView.
 * Supports Escape from Tarkov (EFT), Escape from Tarkov: Arena, or Both simultaneously.
 */
object TwitchScripts {

    private const val CLASSIFY_GAME_FN = """
        const classifyGame = (href, text) => {
          const h = (href || '').toLowerCase();
          const t = (text || '').toLowerCase();
          if (h.includes('escape-from-tarkov-arena') ||
              /tarkov\s*[:\-]?\s*arena|타르코프\s*[:\-]?\s*아레나/.test(t)) {
            return 'arena';
          }
          if (h.includes('escape-from-tarkov') ||
              /escape\s*from\s*tarkov|이스케이프\s*프롬\s*타르코프|battlestate\s*games|\btarkov\b|타르코프/.test(t)) {
            return 'eft';
          }
          return 'other';
        };
        const matchesMode = (gameKey, mode) => {
          if (mode === 'both') return gameKey === 'eft' || gameKey === 'arena';
          return gameKey === mode;
        };
    """

    /**
     * Pre-seeds Twitch localStorage for 160p, muted, collapsed chat/sidebar,
     * drops irc-ws.chat.twitch.tv WebSocket completely (0 chat packets/CPU),
     * throttles stealth requestAnimationFrame to 2fps (30x fewer JS ticks),
     * disables CSS animations/panels, and installs an event-driven mute lock.
     */
    fun enforceUltraLightJs(stealthThrottleRaf: Boolean): String = """
        (function() {
          // 1) Drop Chat IRC WebSocket (irc-ws.chat.twitch.tv) while keeping Hermes/PubSub Drops WS alive
          try {
            if (!window.__tarkovWsGuardInstalled && typeof window.WebSocket === 'function') {
              window.__tarkovWsGuardInstalled = true;
              const NativeWS = window.WebSocket;
              const PatchedWS = function(url, protocols) {
                const u = String(url || '');
                if (u.includes('irc-ws.chat.twitch.tv')) {
                  window.__tarkovBlockedChatWs = (window.__tarkovBlockedChatWs || 0) + 1;
                  const stub = Object.create(NativeWS.prototype);
                  try {
                    Object.defineProperties(stub, {
                      url: { value: u },
                      readyState: { value: NativeWS.CLOSED },
                      bufferedAmount: { value: 0 },
                      protocol: { value: '' },
                      extensions: { value: '' },
                      binaryType: { value: 'blob', writable: true }
                    });
                  } catch (e) {}
                  stub.send = function() {};
                  stub.close = function() {};
                  stub.addEventListener = function() {};
                  stub.removeEventListener = function() {};
                  stub.dispatchEvent = function() { return false; };
                  return stub;
                }
                return protocols !== undefined ? new NativeWS(url, protocols) : new NativeWS(url);
              };
              PatchedWS.prototype = NativeWS.prototype;
              PatchedWS.CONNECTING = NativeWS.CONNECTING;
              PatchedWS.OPEN = NativeWS.OPEN;
              PatchedWS.CLOSING = NativeWS.CLOSING;
              PatchedWS.CLOSED = NativeWS.CLOSED;
              window.WebSocket = PatchedWS;
            }
          } catch (e) {}

          // 2) Throttle requestAnimationFrame from 60fps -> 5fps in stealth mode with isolated ID map
          try {
            window.__tarkovStealthRaf = $stealthThrottleRaf;
            if (!window.__tarkovRafPatched && typeof window.requestAnimationFrame === 'function') {
              window.__tarkovRafPatched = true;
              const nativeRaf = window.requestAnimationFrame.bind(window);
              const nativeCancel = window.cancelAnimationFrame.bind(window);
              const rafMap = new Map();
              let nextSyntheticId = 1000000;
              window.requestAnimationFrame = function(cb) {
                if (window.__tarkovStealthRaf) {
                  const id = ++nextSyntheticId;
                  const tid = setTimeout(() => {
                    rafMap.delete(id);
                    try { cb(performance.now()); } catch (e) {}
                  }, 200);
                  rafMap.set(id, { kind: 'timeout', handle: tid });
                  return id;
                }
                const id = ++nextSyntheticId;
                const nid = nativeRaf((ts) => {
                  rafMap.delete(id);
                  try { cb(ts); } catch (e) {}
                });
                rafMap.set(id, { kind: 'raf', handle: nid });
                return id;
              };
              window.cancelAnimationFrame = function(id) {
                const entry = rafMap.get(id);
                if (!entry) return;
                rafMap.delete(id);
                if (entry.kind === 'timeout') {
                  clearTimeout(entry.handle);
                } else {
                  try { nativeCancel(entry.handle); } catch (e) {}
                }
              };
            }
          } catch (e) {}

          try {
            const nowTs = String(Date.now());
            localStorage.setItem('video-quality', JSON.stringify({ default: '160p30' }));
            localStorage.setItem('s-qs-ts', nowTs);
            localStorage.setItem('video-muted', JSON.stringify({ default: true }));
            localStorage.setItem('volume', '0');
            localStorage.setItem('mature', 'true');
            localStorage.setItem('lowLatencyModeEnabled', 'false');
          } catch (e) {}

          try {
            if (!document.getElementById('tarkov-perf-css')) {
              const style = document.createElement('style');
              style.id = 'tarkov-perf-css';
              style.textContent = [
                '*, *::before, *::after { animation: none !important; transition: none !important; backdrop-filter: none !important; box-shadow: none !important; }',
                '[data-a-target="channel-panels"], .channel-panels, .extensions-dock__layout, .extension-container, .channel-info-content, .home-carousel-info, [data-a-target="community-highlight-stack__card-box"] { display: none !important; }'
              ].join('\n');
              (document.head || document.documentElement).appendChild(style);
            }
          } catch (e) {}

          // Event-driven mute lock (zero setInterval CPU wakeups)
          try {
            const lockMedia = (m) => {
              if (!m || m.__tarkovMutedBound) return;
              m.__tarkovMutedBound = true;
              const enforce = () => {
                try {
                  if (!m.muted) m.muted = true;
                  if (m.volume !== 0) m.volume = 0;
                } catch (e) {}
              };
              enforce();
              m.addEventListener('volumechange', enforce, { passive: true });
              m.addEventListener('play', enforce, { passive: true });
              m.addEventListener('loadedmetadata', enforce, { passive: true });
              m.addEventListener('ended', () => {
                try {
                  if (window.TarkovBridge && typeof window.TarkovBridge.onStreamEnded === 'function') {
                    window.TarkovBridge.onStreamEnded('video_ended');
                  }
                } catch (e) {}
              }, { passive: true });
            };

            document.querySelectorAll('video, audio').forEach(lockMedia);

            if (!window.__tarkovMediaObserver && document.documentElement) {
              window.__tarkovLastPath = location.pathname;
              let lastOfflineCheckAt = 0;
              const notifyOfflineIfDetected = () => {
                try {
                  if (location.pathname !== window.__tarkovLastPath) {
                    window.__tarkovLastPath = location.pathname;
                    window.__tarkovOfflineNotified = false;
                  }
                  if (window.__tarkovOfflineNotified) return;
                  const nowTs = Date.now();
                  if (nowTs - lastOfflineCheckAt < 900) return;
                  lastOfflineCheckAt = nowTs;
                  if (document.querySelector('.channel-status-info--offline, [data-a-target="home-offline-carousel"]')) {
                    window.__tarkovOfflineNotified = true;
                    if (window.TarkovBridge && typeof window.TarkovBridge.onStreamEnded === 'function') {
                      window.TarkovBridge.onStreamEnded('offline_banner');
                    }
                  }
                } catch (e) {}
              };
              const obs = new MutationObserver((muts) => {
                for (const mut of muts) {
                  for (const node of mut.addedNodes) {
                    if (node.nodeType !== 1) continue;
                    if (node.tagName === 'VIDEO' || node.tagName === 'AUDIO') {
                      lockMedia(node);
                    } else if (node.querySelectorAll && node.childElementCount > 0) {
                      const medias = node.querySelectorAll('video, audio');
                      if (medias.length) medias.forEach(lockMedia);
                    }
                  }
                }
                notifyOfflineIfDetected();
              });
              obs.observe(document.documentElement, { childList: true, subtree: true });
              window.__tarkovMediaObserver = obs;
              notifyOfflineIfDetected();
            } else {
              if (location.pathname !== window.__tarkovLastPath) {
                window.__tarkovLastPath = location.pathname;
                window.__tarkovOfflineNotified = false;
              }
            }
          } catch (e) {}

          // Collapse Chat & Left Nav natively (ONLY when currently expanded — never re-open!)
          try {
            const chatCollapseBtn = document.querySelector('button[data-a-target="right-column__toggle-collapse-btn"]');
            if (chatCollapseBtn) {
              const aria = (chatCollapseBtn.getAttribute('aria-label') || '').toLowerCase();
              const shouldCollapse = /collapse|접기|숨기기/.test(aria) && !/expand|펼치기|열기/.test(aria);
              if (shouldCollapse) chatCollapseBtn.click();
            }
            const navCollapseBtn = document.querySelector('button[data-a-target="side-nav-arrow"]');
            if (navCollapseBtn) {
              const aria = (navCollapseBtn.getAttribute('aria-label') || '').toLowerCase();
              const shouldCollapseNav = /collapse|접기/.test(aria) && !/expand|펼치기/.test(aria);
              if (shouldCollapseNav) navCollapseBtn.click();
            }
          } catch (e) {}

          return 'ok';
        })();
    """.trimIndent()

    /**
     * Inspects live stream health, checks whether streamer is playing the target game
     * ('eft', 'arena', or 'both'), keeps chat collapsed, and enforces 160p quality.
     */
    fun checkStreamHealthJs(targetMode: String): String {
        val safeMode = org.json.JSONObject.quote(targetMode)
        return """
        (function() {
          const targetMode = $safeMode;
          $CLASSIFY_GAME_FN
          const result = {
            url: location.href,
            loggedOut: false,
            offline: false,
            isTargetGame: true,
            detectedGame: 'unknown',
            hasVideo: false,
            paused: true,
            muted: true,
            readyState: 0,
            currentTime: 0,
            videoHeight: 0,
            chatCollapsed: true,
            qualityDowngradeTriggered: false,
            playerError: '',
            ownerLogin: '',
            primaryMediaId: '',
            primaryTime: 0,
            primaryReadyState: 0,
            primaryPaused: true,
            primaryAd: false
          };

          try {
            const bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';

            // 1) Click mature content / content classification gate if present
            const matureBtn = document.querySelector(
              'button[data-a-target="player-overlay-mature-accept"], button[data-a-target="content-classification-gate-overlay-start-watching-button"]'
            );
            if (matureBtn && !matureBtn.disabled) {
              matureBtn.click();
            } else {
              const buttons = Array.from(document.querySelectorAll('button'));
              for (const b of buttons) {
                const t = (b.innerText || '').trim();
                if (/^(Start Watching|시청 시작|시청 계속하기)$/i.test(t) && !b.disabled) {
                  b.click();
                  break;
                }
              }
            }

            // 2) Dismiss cookie consent banner
            const consentBtn = document.querySelector('button[data-a-target="consent-banner-accept"]');
            if (consentBtn) consentBtn.click();

            // 3) Keep chat collapsed (check aria-label so we never accidentally re-expand it)
            const collapseBtn = document.querySelector('button[data-a-target="right-column__toggle-collapse-btn"]');
            if (collapseBtn) {
              const aria = (collapseBtn.getAttribute('aria-label') || '').toLowerCase();
              const isStillExpanded = /collapse|접기|숨기기/.test(aria) && !/expand|펼치기|열기/.test(aria);
              if (isStillExpanded) {
                collapseBtn.click();
                result.chatCollapsed = false;
              } else {
                result.chatCollapsed = true;
              }
            } else {
              result.chatCollapsed = !Boolean(document.querySelector('[data-a-target="chat-scroller"]'));
            }

            // 4) Check login state
            if (location.pathname.startsWith('/login') ||
                document.querySelector('button[data-a-target="login-button"]')) {
              result.loggedOut = true;
            }

            // 5) Check player error overlay
            const errEl = document.querySelector('[data-a-target="player-overlay-content-gate"], .content-overlay-gate__content');
            if (errEl) {
              const et = (errEl.innerText || '').trim();
              if (/#[1-5]\d{3}|network error|네트워크 오류|오류가 발생/i.test(et)) {
                result.playerError = et.slice(0, 120);
              }
            }

            // 6) Check live/offline indicators
            const offlineEl = document.querySelector('.channel-status-info--offline, [data-a-target="home-offline-carousel"]');
            const liveBadge = document.querySelector('.live-indicator-container, [data-a-target="player-overlay-live-indicator"], .tw-channel-status-text-indicator');
            if (offlineEl) {
              result.offline = true;
            } else if (!liveBadge && /오프라인|is offline|currently offline/i.test(bodyText.slice(0, 1500))) {
              result.offline = true;
            }

            // 7) Verify streamer is playing matching Tarkov game (ignore Stream Together / guest-star links!)
            const gameLinks = Array.from(document.querySelectorAll('a[data-a-target="stream-game-link"]'))
              .filter((a) => {
                const href = (a.getAttribute('href') || '').toLowerCase();
                return href.includes('/directory/category/') || href.includes('/directory/game/');
              });
            if (gameLinks.length > 0) {
              let matched = false;
              let bestGame = 'other';
              for (const a of gameLinks) {
                const g = classifyGame(a.getAttribute('href'), a.textContent || a.innerText);
                if (bestGame === 'other' && g !== 'other') bestGame = g;
                if (matchesMode(g, targetMode)) {
                  matched = true;
                  bestGame = g;
                  break;
                }
              }
              result.detectedGame = bestGame;
              result.isTargetGame = matched;
            }

            // Observe the named live channel and a unique main player. No playback or credit commands.
            // A generic document video (preview, ad, mini-player, or old navigation) is not evidence.
            try {
              const owners = new Set();
              const links = document.querySelectorAll(
                'a[data-a-target="channel-header-channel-link"], a[data-a-target="channel-header-displayname"], ' +
                '[data-a-target="channel-header-displayname"] a[href], [data-a-target="channel-header-displayname"]'
              );
              links.forEach(el => {
                const a = el.matches('a[href]') ? el : el.closest('a[href]');
                if (!a) {
                  const text = (el.textContent || '').trim();
                  if (el.getAttribute('data-a-target') === 'channel-header-displayname' &&
                      /^[a-z0-9_]{2,30}$/i.test(text)) owners.add(text.toLowerCase());
                  return;
                }
                const u = new URL(a.getAttribute('href'), location.href);
                if (!/^(www\.|m\.)?twitch\.tv$/i.test(u.hostname)) return;
                const m = u.pathname.match(/^\/([a-z0-9_]{2,30})\/?$/i);
                if (m) owners.add(m[1].toLowerCase());
              });
              if (owners.size === 1) result.ownerLogin = Array.from(owners)[0];
              const roots = document.querySelectorAll('[data-a-target="video-player"], [data-test-selector="video-player"]');
              const primary = new Set();
              roots.forEach(root => root.querySelectorAll('video').forEach(v => primary.add(v)));
              result.primaryAd = Boolean(document.querySelector(
                '[data-a-target="video-ad-label"], [data-test-selector="ad-banner-default-text"], [data-a-target="video-ad-countdown"]'
              ));
              if (primary.size === 1 && !result.primaryAd) {
                const v = Array.from(primary)[0];
                // Track DOM/media changes privately in the page. Never return the media URL.
                if (!window.__tdIdentityMedia) window.__tdIdentityMedia = { next: 0, ids: new WeakMap(), doc: String(performance.timeOrigin || Date.now()) };
                const registry = window.__tdIdentityMedia;
                const src = v.currentSrc || '';
                let event = registry.ids.get(v);
                if (!event || event.src !== src) {
                  event = { src: src, id: ++registry.next };
                  registry.ids.set(v, event);
                }
                if (src) result.primaryMediaId = registry.doc + ':' + event.id;
                result.primaryTime = Number(v.currentTime || 0);
                result.primaryReadyState = Number(v.readyState || 0);
                result.primaryPaused = Boolean(v.paused);
              }
            } catch (_) {}

            // 8) Inspect video element, enforce mute & 160p quality
            const video = document.querySelector('video');
            if (video) {
              result.hasVideo = true;
              if (!video.muted) video.muted = true;
              if (video.volume !== 0) video.volume = 0;

              if (video.paused && !result.offline && !result.playerError) {
                try {
                  const p = video.play();
                  if (p && typeof p.catch === 'function') p.catch(() => {});
                } catch (e) {}
              }
              result.paused = Boolean(video.paused);
              result.muted = Boolean(video.muted);
              result.readyState = Number(video.readyState || 0);
              result.currentTime = Number(video.currentTime || 0);
              result.videoHeight = Number(video.videoHeight || 0);

              const isAdPlaying = Boolean(
                document.querySelector('[data-a-target="video-ad-label"], [data-test-selector="ad-banner-default-text"], [data-a-target="video-ad-countdown"]')
              );
              const qAttempts = Number(window.__tarkovQualityAttemptCount || 0);
              const qLastAt = Number(window.__tarkovQualityLastAt || 0);
              const nowTs = Date.now();
              if (!isAdPlaying && result.videoHeight > 240 && qAttempts < 5 && (nowTs - qLastAt) >= 45000) {
                window.__tarkovQualityAttemptCount = qAttempts + 1;
                window.__tarkovQualityLastAt = nowTs;
                try {
                  localStorage.setItem('video-quality', JSON.stringify({ default: '160p30' }));
                  localStorage.setItem('s-qs-ts', String(nowTs));
                  const settingsBtn = document.querySelector('button[data-a-target="player-settings-button"]');
                  if (settingsBtn) {
                    settingsBtn.click();
                    setTimeout(() => {
                      const qItem = document.querySelector('button[data-a-target="player-settings-menu-item-quality"]');
                      if (qItem) {
                        qItem.click();
                        setTimeout(() => {
                          const options = Array.from(document.querySelectorAll('[data-a-target="player-settings-menu"] [role="menuitemradio"], [data-a-target="player-settings-menu"] input[type="radio"]'));
                          const target = options.find((el) => /160p/i.test((el.innerText || el.parentElement?.innerText || ''))) || options[options.length - 1];
                          if (target) target.click();
                          setTimeout(() => {
                            const s2 = document.querySelector('button[data-a-target="player-settings-button"]');
                            if (s2 && s2.getAttribute('aria-expanded') === 'true') s2.click();
                          }, 200);
                        }, 300);
                      }
                    }, 300);
                    result.qualityDowngradeTriggered = true;
                  }
                } catch (e) {}
              }
            }
          } catch (e) {
            result.playerError = String(e);
          }

          return JSON.stringify(result);
        })();
    """.trimIndent()
    }

    /**
     * Scrolls Twitch's real scroll containers (SimpleBar v5 .simplebar-content-wrapper,
     * root-scroller, or any overflow-y:auto/scroll container) instead of window,
     * since Twitch desktop sets body overflow:hidden.
     */
    fun scrollTwitchContainersJs(deltaPx: Int): String = """
        (function() {
          try {
            const seen = new Set();
            const scrollEl = (el) => {
              if (!el || seen.has(el)) return;
              seen.add(el);
              if (el.scrollHeight > el.clientHeight + 20) {
                el.scrollTop = (el.scrollTop || 0) + $deltaPx;
              }
            };
            const known = document.querySelectorAll(
              '.simplebar-content-wrapper, .simplebar-scroll-content, [data-a-target="root-scroller"], .scrollable-area, main'
            );
            for (const el of known) scrollEl(el);
            const allDivs = document.querySelectorAll('div, section');
            for (const el of allDivs) {
              if (seen.has(el)) continue;
              if (el.scrollHeight > el.clientHeight + 80 && el.clientHeight >= 200) {
                const oy = window.getComputedStyle ? window.getComputedStyle(el).overflowY : '';
                if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') {
                  scrollEl(el);
                }
              }
            }
            window.scrollBy(0, $deltaPx);
          } catch (e) {}
          return 'ok';
        })();
    """.trimIndent()

    /**
     * Extracts live Drops-enabled channel logins from either EFT or EFT: Arena directory DOM,
     * prioritizes verified DropsEnabled/드롭활성화됨 tags sorted by viewer count descending,
     * and reports whether Drops are visibly active in the category.
     */
    val EXTRACT_CHANNELS_JS: String = """
        (function() {
          const channels = [];
          const seen = new Set();
          const reserved = new Set([
            'directory', 'downloads', 'jobs', 'turbo', 'p', 'settings',
            'drops', 'inventory', 'subscriptions', 'wallet', 'login',
            'signup', 'search', 'videos', 'following', 'prime', 'bits'
          ]);

          const isOfficialDropTag = (txt) => /^(drops\s*enabled|드롭스?\s*활성화(됨)?|drops)$/i.test((txt || '').trim());

          const parseViewers = (txt) => {
            try {
              const s = (txt || '').replace(/,/g, '');
              let m = s.match(/(\d+(?:\.\d+)?)\s*만/);
              if (m) return Math.round(parseFloat(m[1]) * 10000);
              m = s.match(/(\d+(?:\.\d+)?)\s*천/);
              if (m) return Math.round(parseFloat(m[1]) * 1000);
              m = s.match(/(\d+(?:\.\d+)?)\s*[kK]\b/);
              if (m) return Math.round(parseFloat(m[1]) * 1000);
              m = s.match(/시청자\s*(\d+)/);
              if (m) return parseInt(m[1], 10);
              m = s.match(/(\d+)\s*viewers?/i);
              if (m) return parseInt(m[1], 10);
            } catch (e) {}
            return 0;
          };

          const verifiedDrops = [];
          const fallback = [];
          let hasBsgLive = false;

          try {
            const cards = Array.from(document.querySelectorAll('article, [data-target="directory-first-item"], .tw-tower > div'));

            const extractSlugFromAnchor = (a) => {
              const href = a.getAttribute('href') || '';
              const m = href.match(/^\/([a-zA-Z0-9_]{2,30})(?:\/)?(?:\?.*)?$/);
              if (!m) return null;
              const slug = m[1].toLowerCase();
              if (reserved.has(slug)) return null;
              return slug;
            };

            for (const card of cards) {
              const link = card.querySelector('a[data-a-target="preview-card-channel-link"], a[data-a-target="preview-card-image-link"], a[href^="/"]');
              if (!link) continue;
              const slug = extractSlugFromAnchor(link);
              if (!slug || seen.has(slug)) continue;
              seen.add(slug);

              const cardText = card.innerText || '';
              const viewers = parseViewers(cardText);
              const tagEls = Array.from(card.querySelectorAll('a[href*="/tags/"], button, .tw-tag, span'));
              const hasOfficialTag = tagEls.some(el => isOfficialDropTag(el.innerText));
              if (slug === 'battlestategames') hasBsgLive = true;

              if (hasOfficialTag) {
                verifiedDrops.push({ slug, viewers });
              } else {
                fallback.push({ slug, viewers });
              }
            }

            if (verifiedDrops.length === 0 && fallback.length === 0) {
              const links = Array.from(document.querySelectorAll('a[data-a-target="preview-card-channel-link"], a[data-a-target="preview-card-image-link"]'));
              for (const link of links) {
                const slug = extractSlugFromAnchor(link);
                if (slug && !seen.has(slug)) {
                  seen.add(slug);
                  fallback.push({ slug, viewers: 0 });
                }
              }
            }

            verifiedDrops.sort((a, b) => b.viewers - a.viewers);
            fallback.sort((a, b) => b.viewers - a.viewers);

            const combined = verifiedDrops.concat(fallback);
            for (const item of combined.slice(0, 20)) {
              channels.push(item.slug);
            }
          } catch (e) {}

          return JSON.stringify({
            url: location.href,
            channels,
            verifiedDropCount: verifiedDrops.length,
            hasBsgLive,
            dropsLikelyActive: verifiedDrops.length >= 2 || hasBsgLive
          });
        })();
    """.trimIndent()

    /**
     * Read-only scan of https://www.twitch.tv/drops/inventory for EFT / Arena campaigns
     * matching targetMode. Reports watch-time progress and 100%-completed drops ready to claim
     * directly in Twitch (without attempting automated WebView claiming).
     */
    fun scanInventoryJs(targetMode: String): String {
        val safeMode = org.json.JSONObject.quote(targetMode)
        return """
        (function() {
          const targetMode = $safeMode;
          $CLASSIFY_GAME_FN
          const out = {
            url: location.href,
            loggedOut: false,
            pageLoaded: false,
            targetFound: false,
            eftInProgress: false,
            arenaInProgress: false,
            needsAccountLink: false,
            readyToClaimCount: 0,
            inProgressDropCount: 0,
            claimedInCampaignCount: 0,
            completedDropCount: 0,
            totalDropCount: 0,
            maxProgressPct: -1,
            readyDrops: [],
            claimedDrops: [],
            inProgressDrops: [],
            campaignTitles: [],
            fullyClaimedCampaignIds: [],
            pendingCampaignIds: [],
            unresolvedPendingCampaigns: 0,
            gqlCampaigns: [],
            endTimeTexts: [],
            progressSummaries: []
          };

          try {
            const main = document.querySelector('main') || document.body;
            const mainText = (main && main.innerText) ? main.innerText : '';
            if (location.pathname.startsWith('/login') ||
                document.querySelector('button[data-a-target="login-button"]') ||
                /로그인해야 합니다|log in to view|you must be logged in/i.test(mainText)) {
              out.loggedOut = true;
              return JSON.stringify(out);
            }
            if (mainText.length >= 35 &&
                /진행\s*중|in\s*progress|수령함|획득한\s*보상|claimed|드롭\s*및\s*보상|drops\s*&\s*rewards|보관함|인벤토리|inventory/i.test(mainText)) {
              out.pageLoaded = true;
            }

            const normText = (s) => (s || '').replace(/\s+/g, ' ').trim();
            const isExcludedBtnText = (txt) => /(연결|연동|해제|connect|disconnect|구독|subscrib|prime|프라임|선물|gift|bits|비트|터보|turbo|자세히|learn\s*more|정보|info|이동|go\s*to|참여|participat|닫기|close|취소|cancel)/i.test(txt);
            const isClaimBtnText = (txt) => /^(claim\s*now|claim\s*drop|claim\s*reward|지금\s*받기|드롭\s*받기|드롭스\s*받기|보상\s*받기|지금\s*수령|드롭\s*수령)$/i.test(txt);
            const isClaimButton = (btn) => {
              if (!btn) return false;
              const label = normText(btn.innerText || btn.textContent || btn.getAttribute('aria-label') || '');
              if (isExcludedBtnText(label)) return false;
              if (isClaimBtnText(label)) return true;
              const selfDts = btn.getAttribute('data-test-selector') || '';
              const parentDtsEl = btn.closest ? btn.closest('[data-test-selector*="claim" i]') : null;
              const dts = selfDts + ' ' + (parentDtsEl ? (parentDtsEl.getAttribute('data-test-selector') || '') : '');
              if (/claim/i.test(dts) && /(claim|받기|수령)/i.test(label)) return true;
              return false;
            };
            const isButtonClickable = (btn) => {
              if (!btn || btn.disabled) return false;
              if (btn.getAttribute('aria-disabled') === 'true') return false;
              if (btn.closest && btn.closest('a[href]')) return false;
              const style = window.getComputedStyle ? window.getComputedStyle(btn) : null;
              if (style && (style.display === 'none' || style.visibility === 'hidden' || style.pointerEvents === 'none')) return false;
              return true;
            };
            const isExcludedAncestor = (el) => {
              if (!el || !el.tagName) return true;
              const tag = el.tagName.toUpperCase();
              if (tag === 'MAIN' || tag === 'BODY' || tag === 'HTML' || tag === 'HEADER' || tag === 'NAV') return true;
              if (el.getAttribute && el.getAttribute('role') === 'navigation') return true;
              const t = el.innerText || '';
              if (t.length > 12000) return true;
              if (/(진행\s*중|in\s*progress)/i.test(t) && /(수령함|획득한\s*보상|claimed)/i.test(t) && t.length > 2500) return true;
              const endMatches = t.match(/종료\s*날짜|ends\s*on|end\s*date/gi);
              if (endMatches && endMatches.length > 1) return true;
              const infoMatches = t.match(/드롭\s*정보|about\s*this\s*drop/gi);
              if (infoMatches && infoMatches.length > 1) return true;
              return false;
            };
            const extractRewardHint = (btn, label, limitContainer) => {
              let cur = btn.parentElement;
              for (let i = 0; i < 6 && cur && cur !== limitContainer; i++) {
                const siblingClaims = Array.from(cur.querySelectorAll('button')).filter(b => isClaimButton(b)).length;
                if (siblingClaims > 1) break;
                const t = normText((cur.innerText || '').replace(label, ''));
                if (t.length >= 2 && t.length <= 220) {
                  return t.slice(0, 60);
                }
                cur = cur.parentElement;
              }
              return '';
            };

            const matchedNodes = new Map(); // element -> gameKey ('eft' | 'arena')

            const categoryLinks = Array.from(main.querySelectorAll('a[href*="/directory/category/"]'));
            for (const a of categoryLinks) {
              const gKey = classifyGame(a.getAttribute('href'), a.innerText);
              if (!matchesMode(gKey, targetMode)) continue;

              let node = a;
              let bestNode = null;
              let bestMetric = 0;
              let fallbackNode = null;

              for (let i = 0; i < 10 && node && node.parentElement; i++) {
                node = node.parentElement;
                if (isExcludedAncestor(node)) break;
                const otherGames = node.querySelectorAll('a[href*="/directory/category/"]');
                const uniqueGames = new Set(Array.from(otherGames).map(x => x.getAttribute('href')));
                if (uniqueGames.size > 1) break;

                const claimCount = Array.from(node.querySelectorAll('button')).filter(b => isClaimButton(b)).length;
                const barCount = node.querySelectorAll('[role="progressbar"]').length;
                const metric = claimCount * 10 + barCount;
                if (metric > bestMetric) {
                  bestMetric = metric;
                  bestNode = node;
                } else if (!fallbackNode && (/\d{1,3}%/.test(node.innerText || '') || /campaign/i.test(node.className || ''))) {
                  fallbackNode = node;
                }
              }

              const chosen = bestNode || fallbackNode;
              if (chosen) {
                matchedNodes.set(chosen, gKey);
              }
            }

            if (matchedNodes.size === 0) {
              const sections = Array.from(main.querySelectorAll('.inventory-campaign-section, [data-test-selector*="Campaign"], section'));
              for (const sec of sections) {
                if (isExcludedAncestor(sec)) continue;
                const txt = sec.innerText || '';
                if (txt.length >= 6000) continue;
                const gKey = classifyGame('', txt);
                if (!matchesMode(gKey, targetMode)) continue;
                const otherGames = sec.querySelectorAll('a[href*="/directory/category/"]');
                const uniqueGames = new Set(Array.from(otherGames).map(x => x.getAttribute('href')));
                if (uniqueGames.size <= 1) {
                  matchedNodes.set(sec, gKey);
                }
              }
            }

            const entries = Array.from(matchedNodes.entries()).filter(([c], idx, arr) =>
              !arr.some(([other], j) => j !== idx && other.contains(c) && other !== c)
            );

            if (entries.length > 0) {
              out.targetFound = true;
            }

            const usedNameCounts = new Map();
            let readyIdx = 0;

            for (const [container, gKey] of entries) {
              const gameTag = gKey === 'arena' ? '[아레나]' : '[본편]';
              const cText = container.innerText || '';

              const firstLine = normText((cText.split('\n').map(x => x.trim()).filter(Boolean)[0]) || '');
              if (firstLine && firstLine.length <= 90) {
                out.campaignTitles.push(gameTag + ' ' + firstLine);
              }
              const dateLines = cText.split('\n').map(x => normText(x)).filter(line =>
                /종료\s*날짜|ends|gmt[+-]|\d{1,2}\s*월\s*\d{1,2}\s*일.*(?:\d{1,2}:\d{2})|(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec).*(?:\d{1,2}:\d{2})/i.test(line) && line.length <= 140
              );
              for (const dl of dateLines.slice(0, 4)) {
                if (out.endTimeTexts.indexOf(dl) === -1) out.endTimeTexts.push(dl);
              }

              if (/연결|connect/i.test(cText) && /계정|account|게임\s*계정/i.test(cText)) {
                const connectEl = Array.from(container.querySelectorAll('a, button')).find(el =>
                  /^(연결|연동|connect)$/i.test(normText(el.innerText))
                );
                if (connectEl) out.needsAccountLink = true;
              }

              const buttons = Array.from(container.querySelectorAll('button'));
              const handledBtns = new Set();
              const claimBtnsInContainer = [];
              for (const btn of buttons) {
                if (handledBtns.has(btn)) continue;
                handledBtns.add(btn);
                const label = normText(btn.innerText || btn.textContent || btn.getAttribute('aria-label') || '');
                if (isButtonClickable(btn) && isClaimButton(btn)) {
                  claimBtnsInContainer.push(btn);
                  const rewardHint = extractRewardHint(btn, label, container);
                  const baseLabel = gameTag + ' ' + (rewardHint || ('Tarkov Drop #' + (readyIdx + 1)));
                  const seenCount = (usedNameCounts.get(baseLabel) || 0) + 1;
                  usedNameCounts.set(baseLabel, seenCount);
                  const fullLabel = seenCount > 1 ? (baseLabel + ' (' + seenCount + ')') : baseLabel;
                  readyIdx += 1;
                  out.readyToClaimCount += 1;
                  out.readyDrops.push(fullLabel);
                }
              }

              let hasIncomplete = false;
              let containerInProgress = 0;
              let containerClaimed = 0;

              const readProgressPct = (el) => {
                if (!el) return null;
                const ariaNow = el.getAttribute && el.getAttribute('aria-valuenow');
                if (ariaNow !== null && ariaNow !== '') {
                  const p = parseFloat(ariaNow);
                  if (!isNaN(p)) return p <= 1 && ariaNow.indexOf('.') !== -1 ? Math.round(p * 100) : Math.round(p);
                }
                if (el.tagName && el.tagName.toUpperCase() === 'PROGRESS') {
                  const v = parseFloat(el.getAttribute('value'));
                  const m = parseFloat(el.getAttribute('max') || '100');
                  if (!isNaN(v) && !isNaN(m) && m > 0) {
                    return Math.round((v / m) * 100);
                  }
                }
                return null;
              };

              const extractPctFromText = (txt) => {
                const m = (txt || '').match(/(\d{1,3})\s*%/);
                if (!m) return null;
                const p = parseInt(m[1], 10);
                return isNaN(p) ? null : p;
              };

              const bars = Array.from(container.querySelectorAll('progress, [role="progressbar"]'));
              const barTileSet = new Set();

              // Strategy 1: Inspect the rewards grid tiles directly (handles <progress>, [role="progressbar"],
              // CSS progress bars with "75%/1시간" text, Claim buttons, and Claimed tiles uniformly)
              let gridHandled = false;
              const anchorEl = bars[0] || claimBtnsInContainer[0];
              if (anchorEl) {
                let tile = anchorEl;
                for (let k = 0; k < 6 && tile && tile.parentElement && tile.parentElement !== container; k++) {
                  const p = tile.parentElement;
                  const pChildren = Array.from(p.children || []);
                  const rewardTiles = pChildren.filter(ch => {
                    const t = normText(ch.innerText || '');
                    const hasBar = Boolean(ch.querySelector && ch.querySelector('progress, [role="progressbar"]'));
                    const hasClaim = Boolean(ch.querySelector && Array.from(ch.querySelectorAll('button')).some(b => isClaimButton(b)));
                    const hasPct = /\d{1,3}\s*%/.test(t);
                    const hasMedia = Boolean(ch.querySelector && ch.querySelector('img, svg'));
                    return hasBar || hasClaim || hasPct || (hasMedia && t.length >= 2 && t.length <= 120);
                  });
                  if (rewardTiles.length >= Math.max(1, claimBtnsInContainer.length, bars.length) && rewardTiles.length <= 30) {
                    gridHandled = true;
                    for (const ch of rewardTiles) {
                      const chTxt = normText(ch.innerText || '');
                      const chHasClaim = Array.from(ch.querySelectorAll('button')).some(b => isButtonClickable(b) && isClaimButton(b));
                      if (chHasClaim) continue; // Already counted in readyToClaimCount

                      const chBar = ch.querySelector('progress, [role="progressbar"]');
                      let pct = readProgressPct(chBar);
                      if (pct === null) pct = extractPctFromText(chTxt);

                      if (pct !== null && pct < 100) {
                        hasIncomplete = true;
                        containerInProgress += 1;
                        if (pct > out.maxProgressPct) out.maxProgressPct = pct;
                        const entry = gameTag + ' ' + (chTxt.slice(0, 56) || (pct + '%'));
                        out.progressSummaries.push(entry);
                        out.inProgressDrops.push(entry);
                        barTileSet.add(ch);
                      } else if (pct !== null && pct >= 100) {
                        containerClaimed += 1;
                        const entry = gameTag + ' ' + (chTxt.slice(0, 56) || '100%');
                        out.claimedDrops.push(entry);
                      } else if (
                        /(수령함|수령\s*완료|보상\s*수령함|\bclaimed\b)/i.test(chTxt) &&
                        !/(시청|남음|잠김|필요|watch|remaining|locked)/i.test(chTxt)
                      ) {
                        // Strict claimed check: never miscount locked sequential drops with lock <svg> icons
                        containerClaimed += 1;
                        out.claimedDrops.push(gameTag + ' ' + (chTxt.slice(0, 56) || ('수령 완료 #' + containerClaimed)));
                      }
                    }
                    break;
                  }
                  tile = p;
                }
              }

              // Strategy 2: Fallback if rewards grid wasn't matched as direct sibling tiles
              if (!gridHandled) {
                for (const bar of bars) {
                  const pct = readProgressPct(bar);
                  if (pct !== null) {
                    let cardTxt = '';
                    let cur = bar.parentElement;
                    for (let k = 0; k < 5 && cur && cur !== container; k++) {
                      const barCountHere = cur.querySelectorAll('progress, [role="progressbar"]').length;
                      if (barCountHere > 1) break;
                      const t = normText(cur.innerText || '');
                      if (t.length >= 2 && t.length <= 120) cardTxt = t;
                      cur = cur.parentElement;
                    }
                    const summaryEntry = gameTag + ' ' + (cardTxt.slice(0, 56) || (pct + '%'));
                    if (pct < 100) {
                      hasIncomplete = true;
                      containerInProgress += 1;
                      if (pct > out.maxProgressPct) out.maxProgressPct = pct;
                      out.progressSummaries.push(summaryEntry);
                      out.inProgressDrops.push(summaryEntry);
                    } else {
                      containerClaimed += 1;
                      out.claimedDrops.push(summaryEntry);
                    }
                  }
                }
              }

              // Strategy 3: Always scan text for "<100% / time" patterns (e.g. "75%/1시간") if still 0 inProgress
              if (containerInProgress === 0) {
                const pctMatches = cText.match(/\b(\d{1,2})\s*%/g);
                if (pctMatches && pctMatches.length > 0) {
                  for (const m of pctMatches) {
                    const pct = parseInt(m, 10);
                    if (!isNaN(pct) && pct < 100) {
                      hasIncomplete = true;
                      containerInProgress += 1;
                      if (pct > out.maxProgressPct) out.maxProgressPct = pct;
                    }
                  }
                  const summaryEntry = gameTag + ' 진행률 ' + pctMatches.slice(0, 4).join(' / ');
                  out.progressSummaries.push(summaryEntry);
                  out.inProgressDrops.push(summaryEntry);
                }
              }

              // Never infer completion from reward count or title. Use a scoped explicit ID
              // and official all-claimed wording only, in addition to no pending/claimable reward.
              const exactId = container.getAttribute('data-campaign-id');
              const nestedIds = Array.from(container.querySelectorAll('[data-campaign-id]')).map(el => el.getAttribute('data-campaign-id'));
              const allClaimed = /모든\s*(?:드롭스?|보상)\s*(?:수령|획득)\s*완료|all\s+(?:drops|rewards)\s+claimed/i.test(cText);
              if (exactId && /^[a-zA-Z0-9_-]{1,128}$/.test(exactId) &&
                  nestedIds.every(id => id === exactId) && allClaimed &&
                  !hasIncomplete && containerInProgress === 0 && claimBtnsInContainer.length === 0) {
                if (out.fullyClaimedCampaignIds.indexOf(exactId) === -1) out.fullyClaimedCampaignIds.push(exactId);
              }
              if (containerInProgress > 0 && hasIncomplete) {
                // Only exact scoped IDs from official data attributes or explicit official campaign-detail links.
                const ids=new Set();
                if(exactId && /^[a-zA-Z0-9_-]{1,128}$/.test(exactId)) ids.add(exactId);
                for(const a of container.querySelectorAll('a[href*="/drops/campaigns"]')) {
                  try {
                    const u=new URL(a.getAttribute('href')||'',location.href);
                    if(u.protocol!=='https:'||!['www.twitch.tv','twitch.tv','m.twitch.tv'].includes(u.hostname))continue;
                    const pathId=u.pathname.match(/^\/drops\/campaigns\/([a-zA-Z0-9_-]{1,128})\/?$/)?.[1];
                    const queryId=u.pathname.replace(/\/$/,'')==='/drops/campaigns'?(u.searchParams.get('dropID')||u.searchParams.get('campaignID')):null;
                    const id=pathId||queryId;
                    if(id&&/^[a-zA-Z0-9_-]{1,128}$/.test(id))ids.add(id);
                  }catch(_){}
                }
                if(ids.size===1 && nestedIds.every(id=>ids.has(id))) {
                  const id=Array.from(ids)[0];
                  if(!out.pendingCampaignIds.some(r=>r.id===id&&r.gameKey===gKey))out.pendingCampaignIds.push({id,gameKey:gKey});
                } else out.unresolvedPendingCampaigns++;
              }
              out.inProgressDropCount += containerInProgress;
              out.claimedInCampaignCount += containerClaimed;

              if (hasIncomplete) {
                if (gKey === 'arena') out.arenaInProgress = true;
                if (gKey === 'eft') out.eftInProgress = true;
              }
            }

            // Existing passive network tap may yield structured campaign details from inventory itself.
            out.gqlCampaigns = (Array.isArray(window.__tarkovGqlCampaigns) ? window.__tarkovGqlCampaigns : []).filter(c=>c&&matchesMode(c.gameKey,targetMode));
            out.completedDropCount = out.readyToClaimCount + out.claimedInCampaignCount;
            out.totalDropCount = out.inProgressDropCount + out.completedDropCount;

            // Also scan Twitch's "Claimed / 수령함" section at the bottom of /drops/inventory
            // so already-claimed Tarkov/Arena drops appear under [수령 완료] in the drop list dialog.
            try {
              const claimedHeadings = Array.from(main.querySelectorAll('h1, h2, h3, h4, p, span')).filter(el =>
                /^(수령함|획득한\s*보상|claimed)$/i.test(normText(el.innerText || ''))
              );
              const claimedSeen = new Set(out.claimedDrops);
              for (const h of claimedHeadings) {
                const sec = h.parentElement && h.parentElement.parentElement ? h.parentElement.parentElement : h.parentElement;
                if (!sec) continue;
                const cards = Array.from(sec.querySelectorAll('div, li, article'));
                for (const card of cards) {
                  const ct = normText(card.innerText || '');
                  if (ct.length < 6 || ct.length > 160) continue;
                  if (card.querySelector('[role="progressbar"]')) continue;
                  const gKey = classifyGame('', ct);
                  if (!matchesMode(gKey, targetMode)) continue;
                  // Prefer leaf-ish reward cards (no nested block card matching the game inside)
                  if (Array.from(card.querySelectorAll('div, li, article')).some(ch => {
                    const t2 = normText(ch.innerText || '');
                    return t2.length >= 6 && t2.length <= 160 && matchesMode(classifyGame('', t2), targetMode);
                  })) continue;
                  const gTag = gKey === 'arena' ? '[아레나]' : '[본편]';
                  const cleanTitle = ct
                    .replace(/Escape from Tarkov: Arena|Escape from Tarkov|이스케이프 프롬 타르코프/gi, '')
                    .replace(/\s+/g, ' ')
                    .trim()
                    .slice(0, 56);
                  const entry = gTag + ' ' + (cleanTitle || 'Tarkov Drop');
                  if (!claimedSeen.has(entry) && out.claimedDrops.length < 30) {
                    claimedSeen.add(entry);
                    out.claimedDrops.push(entry);
                  }
                }
              }
            } catch (e) {}
          } catch (e) {
            out.progressSummaries.push('파싱 오류: ' + String(e));
          }

          return JSON.stringify(out);
        })();
    """.trimIndent()
    }

    /**
     * Passively taps Twitch's own read-only GQL responses (ViewerDropsDashboard / DropsCampaignDetails)
     * as /drops/campaigns loads, capturing exact Tarkov & Arena campaign names and ISO-8601 startAt/endAt
     * without modifying any request or needing to scroll 100+ DOM accordions.
     */
    val INSTALL_CAMPAIGN_GQL_TAP_JS: String = """
        (function() {
          try {
            if (window.__tarkovCampaignGqlTapInstalled) return 'already';
            window.__tarkovCampaignGqlTapInstalled = true;
            window.__tarkovGqlCampaigns = window.__tarkovGqlCampaigns || [];
            window.__tarkovGqlTotalCount = window.__tarkovGqlTotalCount || 0;
            window.__tarkovGqlResponseSeen = false;

            const classifyGqlGame = (slug, name, campName) => {
              const s = (slug || '').toLowerCase();
              const combined = ((name || '') + ' ' + (campName || '')).toLowerCase();
              if (s.includes('escape-from-tarkov-arena') || /tarkov\s*[:\-]?\s*arena|타르코프\s*[:\-]?\s*아레나/.test(combined)) {
                return 'arena';
              }
              if (s.includes('escape-from-tarkov') || /escape\s*from\s*tarkov|이스케이프\s*프롬\s*타르코프|battlestate\s*games|\btarkov\b|타르코프/.test(combined)) {
                return 'eft';
              }
              return 'other';
            };

            const rememberCampaign = (c) => {
              if (!c || typeof c !== 'object' || !c.id) return;
              const gSlug = (c.game && (c.game.slug || c.game.name)) || '';
              const gName = (c.game && (c.game.displayName || c.game.name)) || '';
              const cName = c.name || '';
              const gKey = classifyGqlGame(gSlug, gName, cName);
              const id = String(c.id);
              const old = window.__tarkovGqlCampaigns.find(x => x.id === id);
              if (gKey !== 'eft' && gKey !== 'arena' && !old) return;
              const next = Object.assign({}, old || {}, { id });
              if (gKey === 'eft' || gKey === 'arena') {
                next.gameKey = gKey;
                next.gameName = gName || (gKey === 'arena' ? 'Escape from Tarkov: Arena' : 'Escape from Tarkov');
                next.game = { slug: gSlug, displayName: next.gameName };
              }
              if (cName) next.name = cName;
              if (c.startAt) next.startAt = c.startAt;
              if (c.endAt) next.endAt = c.endAt;
              if (c.status) next.status = c.status;
              if (c.allow && typeof c.allow === 'object') {
                // Keep only public participant metadata, never viewer identifiers.
                const allow = Object.assign({}, (old && old.allow) || {});
                if (typeof c.allow.isEnabled === 'boolean') allow.isEnabled = c.allow.isEnabled;
                if (Array.isArray(c.allow.channels)) {
                  allow.channels = c.allow.channels.map(ch => ({ login: (ch && ch.login) || '', name: (ch && ch.name) || '' }));
                }
                if (typeof allow.isEnabled === 'boolean' || Array.isArray(allow.channels)) next.allow = allow;
              }
              if (Array.isArray(c.timeBasedDrops)) {
                next.timeBasedDrops = c.timeBasedDrops.filter(d => d && typeof d === 'object').map(d => {
                  const drop = { id: d.id || '', startAt: d.startAt || '', endAt: d.endAt || '' };
                  for (const key of ['requiredMinutesWatched','requiredSubs','requiredSubscriptions','requiredSubscriptionCount']) {
                    if (typeof d[key] === 'number' && Number.isFinite(d[key])) drop[key] = d[key];
                  }
                  if (d.self && typeof d.self === 'object') {
                    drop.self = {};
                    if (typeof d.self.currentMinutesWatched === 'number') drop.self.currentMinutesWatched = d.self.currentMinutesWatched;
                    if (typeof d.self.isClaimed === 'boolean') drop.self.isClaimed = d.self.isClaimed;
                  }
                  return drop;
                });
              }
              if (old) window.__tarkovGqlCampaigns[window.__tarkovGqlCampaigns.indexOf(old)] = next;
              else window.__tarkovGqlCampaigns.push(next);
            };
            const collectFromNode = (node, depth) => {
              if (!node || depth > 8) return;
              if (Array.isArray(node)) {
                for (let i = 0; i < node.length; i++) collectFromNode(node[i], depth + 1);
                return;
              }
              if (typeof node !== 'object') return;
              if (Array.isArray(node.dropCampaignsInProgress)) {
                node.dropCampaignsInProgress.forEach(row=>{ const c=row&&row.dropCampaign?row.dropCampaign:row; if(c&&c.id&&c.game)rememberCampaign(c); });
                window.__tarkovGqlResponseSeen = true;
              }
              if (Array.isArray(node.dropCampaigns)) {
                window.__tarkovGqlTotalCount = Math.max(window.__tarkovGqlTotalCount, node.dropCampaigns.length);
                window.__tarkovGqlResponseSeen = true;
                node.dropCampaigns.forEach(rememberCampaign);
              }
              if (node.dropCampaign && typeof node.dropCampaign === 'object') rememberCampaign(node.dropCampaign);
              const keys = Object.keys(node);
              for (let i = 0; i < keys.length; i++) {
                const k = keys[i];
                if (k === 'timeBasedDrops' || k === 'imageURL' || k === 'allow' || k === 'self') continue;
                const v = node[k];
                if (v && typeof v === 'object') collectFromNode(v, depth + 1);
              }
            };

            const origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function() {
                const urlArg = arguments[0];
                const urlStr = typeof urlArg === 'string' ? urlArg : (urlArg && urlArg.url ? urlArg.url : '');
                const promise = origFetch.apply(this, arguments);
                if (urlStr && urlStr.includes('gql.twitch.tv')) {
                  promise.then((resp) => {
                    try {
                      if (!resp || !resp.ok) return;
                      resp.clone().json().then((data) => {
                        try { collectFromNode(data, 0); } catch (e) {}
                      }).catch(() => {});
                    } catch (e) {}
                  }).catch(() => {});
                }
                return promise;
              };
            }
          } catch (e) {}
          return 'installed';
        })();
    """.trimIndent()

    // Campaign-only scroll with a viewport-overlap step. It reports the current
    // bottom instead of treating the first matching card as the end of the list.
    val SCROLL_CAMPAIGN_PAGE_STEP_JS = """
        (function() {
          const seen = new Set();
          let more = false;
          let count = 0;
          const scroll = el => {
            if (!el || seen.has(el)) return;
            seen.add(el);
            if (el.clientHeight < 80 || el.scrollHeight <= el.clientHeight + 2) return;
            count++;
            const end = el.scrollHeight - el.clientHeight;
            const step = Math.max(64, Math.floor(el.clientHeight * 0.8));
            el.scrollTop = Math.min(end, (el.scrollTop || 0) + step);
            if (el.scrollTop < end - 2) more = true;
          };
          try {
            scroll(document.scrollingElement);
            const main=document.querySelector('main');
            const hasCampaignList=el=>main && (el===main || el.contains(main) || (main.contains(el) &&
              el.querySelector('button[aria-expanded], [role="button"][aria-expanded], [data-campaign-id], [data-test-selector*="DropsCampaign"]')));
            for (const el of document.querySelectorAll('.simplebar-content-wrapper, .simplebar-scroll-content, [data-a-target="root-scroller"], .scrollable-area, main')) if(hasCampaignList(el))scroll(el);
            if(main)for (const el of main.querySelectorAll('div, section')) {
              if (el.clientHeight < 200 || el.scrollHeight <= el.clientHeight + 80 || !hasCampaignList(el)) continue;
              const oy = window.getComputedStyle ? window.getComputedStyle(el).overflowY : '';
              if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') scroll(el);
            }
            return JSON.stringify({ bottom: count > 0 && !more, containers: count });
          } catch (e) { return JSON.stringify({ bottom: false, containers: count }); }
        })();
    """.trimIndent()

    /**
     * Scans https://www.twitch.tv/drops/campaigns to detect whether Escape from Tarkov
     * and/or Escape from Tarkov: Arena official Drops campaigns are active.
     * Combines passively captured GQL ViewerDropsDashboard data with DOM accordion inspection.
     */
    fun checkTarkovCampaignJs(targetMode: String, expandMatching: Boolean = true): String {
        val safeMode = org.json.JSONObject.quote(targetMode)
        return """
        (function() {
          const targetMode = $safeMode;
          const expandMatching = $expandMatching;
          $CLASSIFY_GAME_FN
          const out = {
            url: location.href,
            loggedOut: false,
            active: false,
            eftActive: false,
            arenaActive: false,
            eftTitle: '',
            arenaTitle: '',
            expandedJustNow: false,
            gqlReady: Boolean(window.__tarkovGqlResponseSeen),
            gqlCampaigns: [],
            participantRules: [],
            participantScopeUnresolved: false,
            participantHeadingCount: 0,
            targetCollapsedCount: 0,
            expandedButtonCount: 0,
            gqlWatchableCount: 0,
            gqlUnknownCount: 0,
            gqlNonWatchableCount: 0,
            domWatchableCount: 0,
            domNonWatchCount: 0,
            readyState: String(document.readyState || ''), bodyTextLength: 0, mainTextLength: 0, scriptCount: 0,
            viewportWidth: Number(window.innerWidth || 0), viewportHeight: Number(window.innerHeight || 0),
            scanError: false,
            endTimeTexts: [],
            totalCampaigns: Number(window.__tarkovGqlTotalCount || 0)
          };

          try {
            const main = document.querySelector('main') || document.body;
            const mainText = (main && main.innerText) ? main.innerText : '';
            out.bodyTextLength = (document.body && document.body.innerText || '').length;
            out.mainTextLength = mainText.length;
            out.scriptCount = document.querySelectorAll ? document.querySelectorAll('script').length : 0;

            if (location.pathname.startsWith('/login') ||
                document.querySelector('button[data-a-target="login-button"]') ||
                /로그인해야 합니다|log in to view|you must be logged in/i.test(mainText)) {
              out.loggedOut = true;
              return JSON.stringify(out);
            }

            // 1) Read passively captured GQL ViewerDropsDashboard campaigns first (instant, no scroll needed!)
            const gqlList = Array.isArray(window.__tarkovGqlCampaigns) ? window.__tarkovGqlCampaigns : [];
            const nowMs = Date.now();
            const gqlCompletedIds = new Set();
            const positiveSubs = d => ['requiredSubs','requiredSubscriptions','requiredSubscriptionCount'].some(k=>Number(d[k] || 0)>0);
            for (const c of gqlList) {
              if (!c || !matchesMode(c.gameKey, targetMode)) continue;
              const statusUpper = String(c.status || '').toUpperCase();
              const endMs = c.endAt ? Date.parse(c.endAt) : NaN;
              const isExpired = statusUpper === 'EXPIRED' || (!isNaN(endMs) && endMs < nowMs - 60000);
              if (isExpired) continue;
              out.gqlCampaigns.push(Object.assign({}, c, { status: statusUpper || 'ACTIVE' }));
              const drops = Array.isArray(c.timeBasedDrops) ? c.timeBasedDrops : null;
              const watchDrops = (drops || []).filter(d => d && Number(d.requiredMinutesWatched || 0)>0 && !positiveSubs(d));
              const unknownDetails = !drops || drops.some(d=>!d || (!positiveSubs(d) && (typeof d.requiredMinutesWatched !== 'number' || !Number.isFinite(d.requiredMinutesWatched) || d.requiredMinutesWatched<0)));
              const hasWatchEvidence = watchDrops.length > 0;
              const allWatchDone = !unknownDetails && hasWatchEvidence && watchDrops.every(d=>d.self &&
                (d.self.isClaimed===true || Number(d.self.currentMinutesWatched ?? -1)>=Number(d.requiredMinutesWatched)));
              if(allWatchDone) gqlCompletedIds.add(String(c.id));
              if (hasWatchEvidence && !allWatchDone && c.endAt && out.endTimeTexts.indexOf(c.endAt) === -1) out.endTimeTexts.push(c.endAt);
              if (hasWatchEvidence) out.gqlWatchableCount++;
              else if (unknownDetails) out.gqlUnknownCount++;
              else out.gqlNonWatchableCount++;
              if (statusUpper !== 'UPCOMING' && hasWatchEvidence && !allWatchDone) {
                if (c.gameKey === 'arena') {
                  out.arenaActive = true;
                  const title = (c.name || 'Escape from Tarkov: Arena').slice(0, 110);
                  if (!out.arenaTitle.split(' / ').includes(title)) out.arenaTitle = [out.arenaTitle, title].filter(Boolean).join(' / ');
                } else if (c.gameKey === 'eft') {
                  out.eftActive = true;
                  const title = (c.name || 'Escape from Tarkov').slice(0, 110);
                  if (!out.eftTitle.split(' / ').includes(title)) out.eftTitle = [out.eftTitle, title].filter(Boolean).join(' / ');
                }
              }
            }

            // 2) DOM inspection fallback (works even if GQL fired before hook or page used cached state)
            const accordions = Array.from(main.querySelectorAll('button[aria-expanded], .accordion-header, [data-test-selector*="DropsCampaign"], a[href*="escape-from-tarkov"]'));
            if (accordions.length > out.totalCampaigns) {
              out.totalCampaigns = accordions.length;
            }

            const collectDates = (rawTxt) => {
              const lines = (rawTxt || '').split('\n').map(s => s.replace(/\s+/g, ' ').trim());
              for (const line of lines) {
                if (line.length > 200) continue;
                if (/\d{1,2}\s*월\s*\d{1,2}\s*일.*(?:\d{1,2}:\d{2})|(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec).*(?:\d{1,2}:\d{2})/i.test(line)) {
                  if (out.endTimeTexts.indexOf(line) === -1 && out.endTimeTexts.length < 16) {
                    out.endTimeTexts.push(line);
                  }
                }
              }
            };

            // Only explicit game labels in a card header/category link qualify. A title or
            // mere mention of Tarkov (e.g. a subscription reward) is not watch evidence.
            const fullGameFromHeader = text => {
              const t = (text || '').replace(/\s+/g,' ').trim();
              if (!/Escape\s+from\s+Tarkov|이스케이프\s*프롬\s*타르코프/i.test(t)) return '';
              return classifyGame('',t);
            };
            const cardHeaderButtons = el => Array.from(el.querySelectorAll('button[aria-expanded],[role="button"][aria-expanded]')).filter(b => {
              for(let p=b.parentElement;p&&p!==el;p=p.parentElement) if(p.getAttribute && p.getAttribute('role')==='region') return false;
              return el.getAttribute('role')!=='region';
            });
            const fullTargetCard = button => {
              const g=fullGameFromHeader(button.innerText || '');
              if(g) return matchesMode(g,targetMode);
              for(let p=button.parentElement,d=0;p&&p!==main&&d<5;p=p.parentElement,d++) {
                if(cardHeaderButtons(p).length!==1) break;
                const cats=new Set(Array.from(p.querySelectorAll('a[href*="/directory/category/"]')).map(a=>classifyGame(a.getAttribute('href')||'','')));
                if(cats.size===1) return matchesMode(Array.from(cats)[0],targetMode);
              }
              return false;
            };
            const attempted = window.__tarkovExpandedCardButtons || (window.__tarkovExpandedCardButtons=new WeakSet());
            for (const button of main.querySelectorAll('button[aria-expanded],[role="button"][aria-expanded]')) {
              if(button.getAttribute('aria-expanded')!=='false'||!fullTargetCard(button)) continue;
              out.targetCollapsedCount++;
              if(expandMatching && !attempted.has(button) && out.expandedButtonCount<12) {
                attempted.add(button);
                try {button.click();out.expandedButtonCount++;out.expandedJustNow=true;} catch (_) {}
              }
            }
            // An exact instruction heading may be rendered as a plain DIV/ARIA heading, not just H3.
            const participantHeadings = Array.from(main.querySelectorAll('h1,h2,h3,h4,h5,h6,p,span,strong,div,[role="heading"]')).filter(el =>
              /^(드롭(?:스)?\s*(?:획득|받는)\s*방법|how\s+to\s+(?:earn|get)(?:\s+the)?\s+drops?)\s*[:：]?$/i.test((el.innerText || '').replace(/\s+/g,' ').trim())
              && !Array.from(el.children || []).some(ch => (ch.innerText || '').replace(/\s+/g,' ').trim() === (el.innerText || '').replace(/\s+/g,' ').trim())
            );
            out.participantHeadingCount=participantHeadings.length;
            // Keep title/date discovery local to the same card as its proven watch instruction.
            const usedInstructionRows = new Set();
            const accordionCount = el => cardHeaderButtons(el).length;
            // A region is often only the body of an ARIA accordion. Its adjacent
            // header is part of the same card; a wrapper holding two headers is not.
            const collapsedOnly = el => accordionCount(el) === 1 &&
              cardHeaderButtons(el)[0].getAttribute('aria-expanded') !== 'true';
            const cardBoundary = el => (el.tagName === 'SECTION' && el.getAttribute('role') !== 'region') ||
              (accordionCount(el) === 1 && !collapsedOnly(el)) ||
              Boolean(el.getAttribute('data-campaign-id'));
            const categorySet = el => new Set(Array.from(el.querySelectorAll('a[href*="/directory/category/"]')).map(a => classifyGame(a.getAttribute('href') || '', '')));

            const routeLink = (a) => {
              try {
                const u = new URL(a.getAttribute('href') || '', location.href);
                if (u.protocol !== 'https:' || !['www.twitch.tv', 'twitch.tv', 'm.twitch.tv'].includes(u.hostname)) return null;
                const parts = u.pathname.split('/').filter(Boolean);
                if (parts.length === 3 && parts[0] === 'directory' && parts[1] === 'category') {
                  const game = classifyGame(u.pathname, '');
                  return { game };
                }
                if (parts.length !== 1 || !/^[a-z0-9_]{2,30}$/i.test(parts[0])) return null;
                const login = parts[0].toLowerCase();
                if (['directory','drops','settings','inventory','login','signup','search','videos','subscriptions','wallet','turbo','prime'].includes(login)) return null;
                // A hidden link, generic "and others", category label, or unlabeled link is not an explicitly shown streamer.
                const label = (a.innerText || '').trim().replace(/^@/, '').replace(/\s+(?:외\s*(?:대상|[0-9]+명)|and\s+(?:others|more))$/i, '').trim().toLowerCase();
                const generic = !label || /^(?:외\s*(?:대상|\d+명)|and\s+(?:others|more)|more|더보기|other\s+(?:channels?|streams?)|참여\s*중인.*|participating\s+.*)$/i.test(label);
                // A distinct display name written in another alphabet is valid only on a visible
                // Twitch channel anchor; generic/hidden links and unexplained ASCII mismatches cannot authorize a route.
                const localized = label.length <= 30 && !/\s/.test(label) && /[^\x00-\x7f]/.test(label) &&
                  !/외\s*(?:대상|\d+명)|and\s+(?:others|more)|더보기|참여\s*중인|participating|타르코프|tarkov|^(?:여기|클릭|방송|채널|더보기|기타|자세히|보기|생방송)$/i.test(label);
                if (generic || (label !== login && !localized)) return { unverifiedLogin: true };
                return { login };
              } catch (_) { return null; }
            };
            const headingIds = window.__tarkovParticipantHeadingIds || (window.__tarkovParticipantHeadingIds = new WeakMap());
            const seenHeadings = new Set();
            const unresolvedScopes = window.__tarkovUnresolvedParticipantScopes || (window.__tarkovUnresolvedParticipantScopes = new Set());
            const nonWatchScopes = window.__tarkovNonWatchParticipantScopes || (window.__tarkovNonWatchParticipantScopes = new Set());
            const headingKey = h => {
              if (!headingIds.has(h)) {
                window.__tarkovParticipantHeadingCounter = (window.__tarkovParticipantHeadingCounter || 0) + 1;
                headingIds.set(h, 'row:' + window.__tarkovParticipantHeadingCounter);
              }
              return headingIds.get(h);
            };
            for (const heading of participantHeadings) {
              const scopeKey = headingKey(heading);
              seenHeadings.add(scopeKey);
              unresolvedScopes.delete(scopeKey);
              nonWatchScopes.delete(scopeKey);
              let scope = heading.parentElement;
              for (let d = 0; d < 8 && scope && scope !== main; d++, scope = scope.parentElement) {
                if (participantHeadings.filter(h => scope.contains(h)).length !== 1 || accordionCount(scope) > 1 || collapsedOnly(scope)) break;
                const instruction = (scope.innerText || '').trim();
                if (instruction.length > 12000) break;
                // A watch instruction is required; paid/sub-only or ended cards cannot produce a route.
                const watchable = /(?:[0-9]+\s*(?:시간|분|hours?|minutes?|hrs?|mins?))[\s\S]{0,100}(?:시청|watch)|(?:시청|watch)[\s\S]{0,100}[0-9]+\s*(?:시간|분|hours?|minutes?|hrs?|mins?)/i.test(instruction);
                const notActive = /(?:만료됨|종료됨|예정된 캠페인|모든 보상 수령 완료|expired|campaign ended|upcoming campaign|all rewards claimed)/i.test(instruction);
                const scopeGames = categorySet(scope);
                if (scopeGames.has('other') || scopeGames.size > 1) break;
                const scopedHeaderGames = new Set(Array.from(scope.querySelectorAll('h1,h2,h3,h4,h5,[role="heading"],button[aria-expanded],[role="button"][aria-expanded]')).map(h=>fullGameFromHeader(h.innerText || '')).filter(Boolean));
                const scopedGames = new Set([...scopeGames,...scopedHeaderGames]);
                const targetScope = scopedGames.size===1 && matchesMode(Array.from(scopedGames)[0],targetMode);
                // Explicit paid-only/ended/claimed evidence is a *resolved* non-watch card, not an active route.
                const paidOnly = /(?:gift|buy|purchase)\s+(?:\d+\s+)?(?:subscriptions?|subs?)|\b\d+\s+(?:subscriptions?|subs?)\b|구독(?:권)?[\s\S]{0,25}(?:선물|구매|결제)|\d+\s*(?:개(?:의)?)?\s*구독/i.test(instruction);
                if (notActive || !watchable) {
                  if (cardBoundary(scope)) {
                    if (targetScope) {
                      if(notActive || paidOnly) nonWatchScopes.add(scopeKey);
                      else unresolvedScopes.add(scopeKey);
                    }
                    break;
                  }
                  continue;
                }
                const rows = Array.from(scope.querySelectorAll('li,p,div')).filter(el => {
                  const t = (el.innerText || '').trim();
                  return t.length < 700 && /참여\s*중인|participating\s+(?:live\s+)?(?:channels?|streams?)/i.test(t) && el.querySelectorAll('a[href]').length > 0;
                });
                // Prefer a complete semantic instruction row rather than a nested one-link fragment.
                const semantic = rows.filter(el => ['LI','P'].includes(el.tagName));
                const candidates = semantic.length ? semantic : rows;
                const row = candidates.sort((a,b) => b.querySelectorAll('a[href]').length-a.querySelectorAll('a[href]').length || (a.innerText||'').length-(b.innerText||'').length)[0];
                if (!row || usedInstructionRows.has(row)) { if (cardBoundary(scope)) break; continue; }
                const exactRows = semantic.length ? semantic.filter(el => !semantic.some(other => el !== other && other.contains(el))) : [row];
                const rowText = exactRows.map(el => el.innerText || '').join(' ');
                const links = Array.from(new Set(exactRows.reduce((all,el) => all.concat(Array.from(el.querySelectorAll('a[href]'))), []))).map(routeLink).filter(Boolean);
                const logins = Array.from(new Set(links.map(l => l.login).filter(Boolean)));
                const rowGames = new Set(links.map(l => l.game).filter(Boolean));
                let games = new Set(rowGames);
                let ancestor = scope;
                let campaignId = '';
                let outside = games.has('other') || games.size > 1;
                for (let j = 0; j < 7 && ancestor && ancestor !== main; j++, ancestor = ancestor.parentElement) {
                  if (participantHeadings.filter(h => ancestor.contains(h)).length !== 1 || accordionCount(ancestor) > 1 || collapsedOnly(ancestor)) { outside = true; break; }
                  const categoryGames = categorySet(ancestor);
                  if (categoryGames.has('other') || categoryGames.size > 1 ||
                      (games.size && categoryGames.size && Array.from(games)[0] !== Array.from(categoryGames)[0])) { outside = true; break; }
                  const explicitId = ancestor.getAttribute && ancestor.getAttribute('data-campaign-id');
                  if (explicitId && /^[a-zA-Z0-9_-]{1,128}$/.test(explicitId)) campaignId = explicitId;
                  const cardIds = Array.from(ancestor.querySelectorAll('a[href*="/drops/campaigns/"]')).map(a => {
                    try { return new URL(a.getAttribute('href'), location.href).pathname.match(/^\/drops\/campaigns\/([a-zA-Z0-9_-]{1,128})\/?$/)?.[1] || ''; } catch (_) { return ''; }
                  }).filter(Boolean);
                  if (new Set(cardIds).size > 1) { outside = true; break; }
                  if (!campaignId && new Set(cardIds).size === 1) campaignId = cardIds[0];
                  if (games.size === 0) {
                    if (categoryGames.size === 1) games = categoryGames;
                    const hs = Array.from(ancestor.querySelectorAll('h1,h2,h3,h4,h5,[role="heading"],button[aria-expanded],[role="button"][aria-expanded]'));
                    const exactGames = new Set(hs.map(h => fullGameFromHeader(h.innerText || '')).filter(Boolean));
                    if (exactGames.size > 1) { outside = true; break; }
                    if (games.size === 0 && exactGames.size === 1) games = exactGames;
                  }
                  // Never inherit a sibling card's game from the enclosing campaign list.
                  if (cardBoundary(ancestor) || (games.size === 1 && campaignId)) break;
                }
                if (outside || games.size !== 1 || games.has('other')) {
                  // A named instruction with no provable game/card boundary cannot silently
                  // authorize a general-only conclusion. A proven non-target card is excluded.
                  if (!games.has('other') && (logins.length || links.some(l => l.unverifiedLogin))) unresolvedScopes.add(scopeKey);
                  if (outside || cardBoundary(scope)) break;
                  continue;
                }
                const gameKey = Array.from(games)[0];
                // Any explicit named anchor makes this a named-only row; category/others never broaden it.
                const unrestricted = logins.length === 0 && !links.some(l => l.unverifiedLogin) && links.some(l => l.game === gameKey) && !/외\s*(?:대상|\d+명)|and\s+(?:others|more)|더보기/i.test(rowText);
                if (!matchesMode(gameKey,targetMode)) break;
                if (!logins.length && !unrestricted) {
                  // A visible target instruction that cannot be safely classified is not proof
                  // that a general campaign is the only campaign. Keep scanning or wait.
                  unresolvedScopes.add(scopeKey);
                  break;
                }
                out.participantRules.push({ gameKey, logins, unrestricted, campaignId, scopeKey, watchable: true, active: true });
                out.domWatchableCount++;
                if(!campaignId || !gqlCompletedIds.has(campaignId)) collectDates(instruction);
                exactRows.forEach(el => usedInstructionRows.add(el));
                unresolvedScopes.delete(scopeKey);
                break;
              }
            }
            const priorRules = Array.isArray(window.__tarkovParticipantRules) ? window.__tarkovParticipantRules : [];
            const ruleMap = new Map();
            // Re-observed headings replace or invalidate their old row, never union stale names.
            for (const r of priorRules.filter(r => !seenHeadings.has(r.scopeKey)).concat(out.participantRules)) {
              if (!r || !r.scopeKey || !matchesMode(r.gameKey, targetMode)) continue;
              const key = r.scopeKey + ':' + Boolean(r.unrestricted) + ':' + (r.logins || []).slice().sort().join(',');
              ruleMap.set(key, r);
            }
            out.participantRules = Array.from(ruleMap.values());
            window.__tarkovParticipantRules = out.participantRules;
            out.domNonWatchCount = nonWatchScopes.size;
            out.participantScopeUnresolved = unresolvedScopes.size > 0 || out.targetCollapsedCount > 0;
            for (const rule of out.participantRules) {
              if(rule.campaignId && gqlCompletedIds.has(rule.campaignId))continue;
              if (rule.gameKey === 'eft') { out.eftActive=true; if(!out.eftTitle)out.eftTitle='Escape from Tarkov'; }
              if (rule.gameKey === 'arena') { out.arenaActive=true; if(!out.arenaTitle)out.arenaTitle='Escape from Tarkov: Arena'; }
            }

            if (targetMode === 'eft') {
              out.active = out.eftActive;
            } else if (targetMode === 'arena') {
              out.active = out.arenaActive;
            } else {
              out.active = out.eftActive || out.arenaActive;
            }
          } catch (e) { out.scanError = true; }

          return JSON.stringify(out);
        })();
    """.trimIndent()
    }

    /**
     * Scans https://www.twitch.tv/settings/connections to verify whether
     * Escape from Tarkov / Battlestate Games is linked to this Twitch account.
     */
    val CHECK_BSG_CONNECTION_JS: String = """
        (function() {
          const out = {
            url: location.href,
            loggedOut: false,
            pageLoaded: false,
            linked: false,
            matchedLabel: ''
          };

          try {
            const main = document.querySelector('main') || document.body;
            const mainText = (main && main.innerText) ? main.innerText : '';

            if (location.pathname.startsWith('/login') ||
                document.querySelector('button[data-a-target="login-button"]') ||
                /로그인해야 합니다|log in to view|you must be logged in/i.test(mainText)) {
              out.loggedOut = true;
              return JSON.stringify(out);
            }

            // Confirm the connections settings page finished rendering
            const buttons = Array.from(main.querySelectorAll('button'));
            const hasConnText = /other connections|기타 연결|연결 해제|disconnect|recommended connections|추천 연결/i.test(mainText);
            if (hasConnText && buttons.length >= 2) {
              out.pageLoaded = true;
            }

            const isBsgText = (txt) => /escape\s*from\s*tarkov|battlestate\s*games|이스케이프\s*프롬\s*타르코프|\btarkov\b/i.test(txt || '');
            const isDisconnectBtn = (txt) => /disconnect|연결\s*해제|해제/i.test((txt || '').trim());

            // Check each Disconnect/연결 해제 button's surrounding row for Tarkov / Battlestate Games
            for (const btn of buttons) {
              const bText = (btn.innerText || btn.getAttribute('aria-label') || '').trim();
              if (!isDisconnectBtn(bText)) continue;
              let row = btn;
              for (let i = 0; i < 6 && row && row.parentElement; i++) {
                row = row.parentElement;
                const rText = (row.innerText || '').replace(/\s+/g, ' ').trim();
                if (rText.length > 8 && rText.length < 400 && isBsgText(rText)) {
                  out.linked = true;
                  out.pageLoaded = true;
                  const titleEl = row.querySelector('h4, h5, h3, strong, p');
                  const candidate = titleEl ? (titleEl.innerText || '').trim() : '';
                  out.matchedLabel = isBsgText(candidate) ? candidate.slice(0, 60) : 'Escape from Tarkov (BSG)';
                  break;
                }
              }
              if (out.linked) break;
            }
          } catch (e) {}

          return JSON.stringify(out);
        })();
    """.trimIndent()
}
