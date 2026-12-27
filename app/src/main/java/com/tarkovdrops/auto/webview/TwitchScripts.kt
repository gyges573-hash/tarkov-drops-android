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
              /escape\s*from\s*tarkov|이스케이프\s*프롬\s*타르코프|\btarkov\b/.test(t)) {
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
                  return {
                    url: u,
                    readyState: 3,
                    bufferedAmount: 0,
                    protocol: '',
                    extensions: '',
                    binaryType: 'blob',
                    send: function() {},
                    close: function() {},
                    addEventListener: function() {},
                    removeEventListener: function() {},
                    dispatchEvent: function() { return false; }
                  };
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

          // 2) Throttle requestAnimationFrame from 60fps -> 5fps in stealth mode (12x fewer JS ticks, safe for IVS player watchdogs)
          try {
            window.__tarkovStealthRaf = $stealthThrottleRaf;
            if (!window.__tarkovRafPatched && typeof window.requestAnimationFrame === 'function') {
              window.__tarkovRafPatched = true;
              const nativeRaf = window.requestAnimationFrame.bind(window);
              const nativeCancel = window.cancelAnimationFrame.bind(window);
              window.requestAnimationFrame = function(cb) {
                if (window.__tarkovStealthRaf) {
                  return setTimeout(() => {
                    try { cb(performance.now()); } catch (e) {}
                  }, 200);
                }
                return nativeRaf(cb);
              };
              window.cancelAnimationFrame = function(id) {
                clearTimeout(id);
                try { nativeCancel(id); } catch (e) {}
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
              const notifyOfflineIfDetected = () => {
                try {
                  if (window.__tarkovOfflineNotified) return;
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
                    } else if (node.querySelectorAll) {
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
    fun checkStreamHealthJs(targetMode: String): String = """
        (function() {
          const targetMode = '$targetMode';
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
            playerError: ''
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

              if (result.videoHeight > 240 && !window.__tarkovQualityAttempted) {
                window.__tarkovQualityAttempted = true;
                try {
                  localStorage.setItem('video-quality', JSON.stringify({ default: '160p30' }));
                  localStorage.setItem('s-qs-ts', String(Date.now()));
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

    /**
     * Scrolls Twitch's real scroll containers (SimpleBar / root-scroller) instead of window,
     * since Twitch desktop sets body overflow:hidden.
     */
    fun scrollTwitchContainersJs(deltaPx: Int): String = """
        (function() {
          try {
            const els = Array.from(document.querySelectorAll(
              '[data-a-target="root-scroller"], .simplebar-scroll-content, .scrollable-area, main'
            ));
            for (const el of els) {
              if (el && el.scrollHeight > el.clientHeight + 20) {
                el.scrollTop = (el.scrollTop || 0) + $deltaPx;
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
     * Passive observer for Twitch's DropsPage_ClaimDropRewards GQL mutation on /drops/inventory.
     * Does not alter requests or responses; records claim HTTP/GQL status for verification.
     */
    val INSTALL_INVENTORY_CLAIM_OBSERVER_JS: String = """
        (function() {
          try {
            if (window.__tarkovClaimObserverInstalled) return 'ok';
            window.__tarkovClaimObserverInstalled = true;
            window.__tarkovClaimGql = { attempted: 0, succeeded: 0, lastStatus: '', lastError: '' };
            const origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function(input, init) {
                const url = (typeof input === 'string') ? input : ((input && input.url) || '');
                let bodyStr = '';
                try {
                  if (init && typeof init.body === 'string') bodyStr = init.body;
                } catch (e) {}
                const isClaimReq = url.indexOf('gql.twitch.tv') !== -1 && /ClaimDropReward/i.test(bodyStr);
                const promise = origFetch.apply(this, arguments);
                if (isClaimReq) {
                  window.__tarkovClaimGql.attempted += 1;
                  promise.then(function(res) {
                    try {
                      const clone = res.clone();
                      clone.text().then(function(txt) {
                        try {
                          const parsed = JSON.parse(txt);
                          const items = Array.isArray(parsed) ? parsed : [parsed];
                          for (const item of items) {
                            const claim = item && item.data && item.data.claimDropRewards;
                            if (claim && claim.status) {
                              window.__tarkovClaimGql.lastStatus = String(claim.status);
                              if (/ELIGIBLE_FOR_ALL|ALREADY_CLAIMED/i.test(claim.status)) {
                                window.__tarkovClaimGql.succeeded += 1;
                              } else {
                                window.__tarkovClaimGql.lastError = String(claim.status);
                              }
                            } else if (item && item.errors && item.errors.length > 0) {
                              window.__tarkovClaimGql.lastError = String(item.errors[0].message || 'gql_error').slice(0, 80);
                            }
                          }
                        } catch (e) {
                          window.__tarkovClaimGql.lastError = 'http_' + res.status;
                        }
                      }).catch(function() {});
                    } catch (e) {}
                  }).catch(function(err) {
                    window.__tarkovClaimGql.lastError = String(err || 'fetch_err').slice(0, 80);
                  });
                }
                return promise;
              };
            }
          } catch (e) {}
          return 'ok';
        })();
    """.trimIndent()

    /**
     * Scans https://www.twitch.tv/drops/inventory for EFT / Arena watch-time campaigns matching targetMode
     * (excluding paid Sub Reward campaigns), reports ready-to-claim drops, and claims either all
     * (when autoClaim=true and selectedNames is empty) or only the user-selected drop names.
     */
    fun scanAndClaimInventoryJs(
        targetMode: String,
        autoClaim: Boolean,
        selectedNames: List<String> = emptyList()
    ): String {
        val selectedJson = selectedNames.joinToString(
            prefix = "[",
            postfix = "]",
            separator = ","
        ) { org.json.JSONObject.quote(it) }
        return """
        (function() {
          const targetMode = '$targetMode';
          const autoClaim = $autoClaim;
          const selectedNames = $selectedJson;
          const selectiveMode = selectedNames.length > 0;
          const selectedSet = new Set(selectedNames.map(s => String(s || '').trim()));
          $CLASSIFY_GAME_FN
          const out = {
            url: location.href,
            loggedOut: false,
            targetFound: false,
            eftInProgress: false,
            arenaInProgress: false,
            needsAccountLink: false,
            claimedCount: 0,
            readyToClaimCount: 0,
            maxProgressPct: -1,
            claimedNames: [],
            readyDrops: [],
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
              // Never merge two separate campaigns of the same game (e.g., Day 1 Drops + Sub Reward)
              const endMatches = t.match(/종료\s*날짜|ends\s*on|end\s*date/gi);
              if (endMatches && endMatches.length > 1) return true;
              const infoMatches = t.match(/드롭\s*정보|about\s*this\s*drop/gi);
              if (infoMatches && infoMatches.length > 1) return true;
              return false;
            };
            const isSubOrLinkButton = (btn) => {
              if (!btn) return true;
              if (btn.closest && btn.closest('a[href]')) return true;
              const meta = [
                btn.getAttribute('data-test-selector') || '',
                btn.getAttribute('data-a-target') || '',
                btn.getAttribute('aria-label') || ''
              ].join(' ');
              if (/subscrib|purchase|구독|결제/i.test(meta)) return true;
              return false;
            };
            const dispatchRealClick = (btn) => {
              try { btn.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
              try { btn.focus(); } catch (e) {}
              let cx = 20, cy = 20;
              try {
                const r = btn.getBoundingClientRect();
                if (r && r.width > 0 && r.height > 0) {
                  cx = r.left + r.width / 2;
                  cy = r.top + r.height / 2;
                }
              } catch (e) {}
              const opts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 1 };
              try { if (typeof PointerEvent !== 'undefined') btn.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
              try { btn.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
              try { if (typeof PointerEvent !== 'undefined') btn.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
              try { btn.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
              btn.click();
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

            window.__tarkovPendingClaims = window.__tarkovPendingClaims || [];
            window.__tarkovDispatchRealClick = dispatchRealClick;

            for (const [container, gKey] of entries) {
              const gameTag = gKey === 'arena' ? '[아레나]' : '[본편]';
              const cText = container.innerText || '';

              if (/연결|connect/i.test(cText) && /계정|account|게임\s*계정/i.test(cText)) {
                const connectEl = Array.from(container.querySelectorAll('a, button')).find(el =>
                  /^(연결|연동|connect)$/i.test(normText(el.innerText))
                );
                if (connectEl) out.needsAccountLink = true;
              }

              const buttons = Array.from(container.querySelectorAll('button'));
              const handledBtns = new Set();
              const usedNameCounts = new Map();
              let claimIdx = 0;
              for (const btn of buttons) {
                if (handledBtns.has(btn)) continue;
                handledBtns.add(btn);
                const label = normText(btn.innerText || btn.textContent || btn.getAttribute('aria-label') || '');
                if (isButtonClickable(btn) && isClaimButton(btn) && !isSubOrLinkButton(btn)) {
                  const rewardHint = extractRewardHint(btn, label, container);
                  const baseLabel = gameTag + ' ' + (rewardHint || ('Tarkov Drop #' + (claimIdx + 1)));
                  const seenCount = (usedNameCounts.get(baseLabel) || 0) + 1;
                  usedNameCounts.set(baseLabel, seenCount);
                  const fullLabel = seenCount > 1 ? (baseLabel + ' (' + seenCount + ')') : baseLabel;
                  claimIdx += 1;

                  const shouldClick = selectiveMode
                    ? selectedSet.has(fullLabel)
                    : autoClaim;

                  if (shouldClick) {
                    if (btn.dataset.tarkovClaimClicked === '1') continue;
                    btn.dataset.tarkovClaimClicked = '1';
                    dispatchRealClick(btn);
                    window.__tarkovPendingClaims.push({ btn, container, name: fullLabel, rewardHint: rewardHint || '', label });
                    out.claimedCount += 1;
                    out.claimedNames.push(fullLabel);
                  } else {
                    out.readyToClaimCount += 1;
                    out.readyDrops.push(fullLabel);
                  }
                }
              }

              let hasIncomplete = false;
              const bars = Array.from(container.querySelectorAll('[role="progressbar"]'));
              for (const bar of bars) {
                const now = bar.getAttribute('aria-valuenow');
                if (now !== null && now !== '') {
                  const pct = parseInt(now, 10);
                  if (!isNaN(pct) && pct < 100) {
                    hasIncomplete = true;
                    if (pct > out.maxProgressPct) out.maxProgressPct = pct;
                  }
                  const parentTxt = (bar.parentElement && bar.parentElement.parentElement)
                    ? normText(bar.parentElement.parentElement.innerText)
                    : '';
                  out.progressSummaries.push(gameTag + ' ' + (parentTxt.slice(0, 62) || (now + '%')));
                }
              }

              if (bars.length === 0) {
                const pctMatches = cText.match(/\d{1,3}%/g);
                if (pctMatches && pctMatches.length > 0) {
                  for (const m of pctMatches) {
                    const pct = parseInt(m, 10);
                    if (!isNaN(pct) && pct < 100) {
                      hasIncomplete = true;
                      if (pct > out.maxProgressPct) out.maxProgressPct = pct;
                    }
                  }
                  out.progressSummaries.push(gameTag + ' 진행률 ' + pctMatches.slice(0, 3).join(' / '));
                }
              }

              if (hasIncomplete) {
                if (gKey === 'arena') out.arenaInProgress = true;
                if (gKey === 'eft') out.eftInProgress = true;
              }
            }
          } catch (e) {
            out.progressSummaries.push('파싱 오류: ' + String(e));
          }

          return JSON.stringify(out);
        })();
    """.trimIndent()
    }

    /**
     * Verifies which pending Claim clicks actually succeeded (button removed/disabled in DOM
     * or GQL DropsPage_ClaimDropRewards returned success). Keeps unresolved items for optional retry.
     */
    /**
     * Verifies pending Claim clicks by checking:
     * 1) Server-side GQL DropsPage_ClaimDropRewards response (highest authority)
     * 2) Live DOM re-scan of the campaign container (not stale button reference!) to ensure
     *    the button is neither still active, loading/busy, nor re-mounted after an error.
     */
    val VERIFY_CLAIMED_DROPS_JS: String = """
        (function() {
          const confirmed = [];
          const remaining = [];
          const remainingNames = [];
          let loadingCount = 0;
          let rejectReason = '';
          const gql = window.__tarkovClaimGql || { attempted: 0, succeeded: 0, lastStatus: '', lastError: '' };
          try {
            const onInventory = location.pathname.indexOf('/drops/inventory') !== -1;
            const modalEl = document.querySelector('[role="dialog"], [aria-modal="true"]');
            const modalText = modalEl ? (modalEl.innerText || '') : '';
            const hasSubModal = Boolean(modalEl && /구독|subscrib|결제|purchase|gift|선물/i.test(modalText));
            if (!onInventory) {
              rejectReason = '페이지 이동(수령 아님)';
              window.__tarkovPendingClaims = [];
            } else if (hasSubModal) {
              rejectReason = '구독 팝업(수령 아님)';
              window.__tarkovPendingClaims = [];
            } else {
              const pending = Array.isArray(window.__tarkovPendingClaims) ? window.__tarkovPendingClaims : [];
              const normText = (s) => (s || '').replace(/\s+/g, ' ').trim();
              const isStillClaimText = (txt) => /^(claim\s*now|claim\s*drop|claim\s*reward|지금\s*받기|드롭\s*받기|드롭스\s*받기|보상\s*받기|지금\s*수령|드롭\s*수령)$/i.test(txt);
              const findLiveMatchingBtn = (item) => {
                const root = (item.container && document.body.contains(item.container))
                  ? item.container
                  : (document.querySelector('main') || document.body);
                if (!root) return null;
                const btns = Array.from(root.querySelectorAll('button'));
                for (const b of btns) {
                  const txt = normText(b.innerText || b.textContent || b.getAttribute('aria-label') || '');
                  if (!isStillClaimText(txt)) continue;
                  if (item.rewardHint) {
                    let cur = b.parentElement;
                    for (let i = 0; i < 6 && cur && cur !== root; i++) {
                      const ct = normText(cur.innerText || '');
                      if (ct.indexOf(item.rewardHint) !== -1) return b;
                      cur = cur.parentElement;
                    }
                  } else {
                    return b;
                  }
                }
                return null;
              };

              const gqlExplicitFailed = (gql.attempted > 0 && gql.succeeded === 0 && Boolean(gql.lastError));

              for (const item of pending) {
                const containerAlive = !item.container || document.body.contains(item.container);
                const oldBtn = item.btn;
                const oldBtnInDom = Boolean(oldBtn && document.body.contains(oldBtn));
                const oldBtnLoading = Boolean(
                  oldBtnInDom && (
                    oldBtn.disabled ||
                    oldBtn.getAttribute('aria-disabled') === 'true' ||
                    oldBtn.getAttribute('aria-busy') === 'true' ||
                    Boolean(oldBtn.querySelector('[role="progressbar"], .tw-loading-spinner'))
                  )
                );
                const liveBtn = findLiveMatchingBtn(item);
                const liveBtnActive = Boolean(
                  liveBtn && !liveBtn.disabled && liveBtn.getAttribute('aria-disabled') !== 'true'
                );

                if (gql.succeeded > 0 && !liveBtnActive) {
                  confirmed.push(item.name || 'Tarkov Drop');
                } else if (oldBtnLoading && !gqlExplicitFailed) {
                  // Still waiting on Twitch's async ClaimDropReward request — DO NOT count yet!
                  loadingCount += 1;
                  remaining.push(item);
                  remainingNames.push(item.name || 'Tarkov Drop');
                } else if (liveBtnActive || gqlExplicitFailed) {
                  // Re-mounted or still active claim button -> NOT claimed!
                  if (liveBtn) item.btn = liveBtn;
                  remaining.push(item);
                  remainingNames.push(item.name || 'Tarkov Drop');
                } else if (containerAlive && !liveBtn && !oldBtnLoading && !gqlExplicitFailed && gql.attempted === 0) {
                  // Fallback when Twitch cached fetch before hook: button truly vanished from live container
                  confirmed.push(item.name || 'Tarkov Drop');
                } else if (gql.succeeded > 0) {
                  confirmed.push(item.name || 'Tarkov Drop');
                } else {
                  remaining.push(item);
                  remainingNames.push(item.name || 'Tarkov Drop');
                }
              }
              window.__tarkovPendingClaims = remaining;
            }
          } catch (e) {}
          return JSON.stringify({
            confirmedCount: confirmed.length,
            confirmedNames: confirmed,
            remainingCount: remaining.length,
            remainingNames,
            loadingCount,
            rejectReason,
            gqlAttempted: gql.attempted || 0,
            gqlSucceeded: gql.succeeded || 0,
            gqlStatus: gql.lastStatus || '',
            gqlError: gql.lastError || ''
          });
        })();
    """.trimIndent()

    /**
     * Retries clicking any still-active pending Claim buttons once Twitch's integrity script has settled.
     */
    val RETRY_PENDING_CLAIMS_JS: String = """
        (function() {
          let retried = 0;
          try {
            const pending = Array.isArray(window.__tarkovPendingClaims) ? window.__tarkovPendingClaims : [];
            const clickFn = window.__tarkovDispatchRealClick || function(b) { b.click(); };
            for (const item of pending) {
              const btn = item.btn;
              if (btn && document.body.contains(btn) && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true') {
                clickFn(btn);
                retried += 1;
              }
            }
          } catch (e) {}
          return JSON.stringify({ retried });
        })();
    """.trimIndent()

    /**
     * Scans https://www.twitch.tv/drops/campaigns to detect whether Escape from Tarkov
     * and/or Escape from Tarkov: Arena official Drops campaigns are active.
     */
    fun checkTarkovCampaignJs(targetMode: String): String = """
        (function() {
          const targetMode = '$targetMode';
          $CLASSIFY_GAME_FN
          const out = {
            url: location.href,
            loggedOut: false,
            active: false,
            eftActive: false,
            arenaActive: false,
            eftTitle: '',
            arenaTitle: '',
            totalCampaigns: 0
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

            const accordions = Array.from(main.querySelectorAll('button[aria-expanded], .accordion-header, [data-test-selector*="DropsCampaign"], a[href*="escape-from-tarkov"]'));
            out.totalCampaigns = accordions.length;

            const inspectText = (href, txt) => {
              const g = classifyGame(href, txt);
              if (g === 'arena' && !out.arenaActive) {
                out.arenaActive = true;
                out.arenaTitle = (txt || 'Escape from Tarkov: Arena').slice(0, 110);
              } else if (g === 'eft' && !out.eftActive) {
                out.eftActive = true;
                out.eftTitle = (txt || 'Escape from Tarkov').slice(0, 110);
              }
            };

            for (const el of accordions) {
              const href = el.getAttribute ? (el.getAttribute('href') || '') : '';
              const txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
              if (href || txt) inspectText(href, txt);
            }

            if (!out.eftActive && !out.arenaActive) {
              const candidates = Array.from(main.querySelectorAll('h3, h4, h5, p, a, button, span'));
              for (const el of candidates) {
                const href = el.getAttribute ? (el.getAttribute('href') || '') : '';
                const txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
                if (href.includes('escape-from-tarkov') || (txt.length >= 6 && txt.length <= 160)) {
                  inspectText(href, txt);
                }
              }
            }

            if (targetMode === 'eft') {
              out.active = out.eftActive;
            } else if (targetMode === 'arena') {
              out.active = out.arenaActive;
            } else {
              out.active = out.eftActive || out.arenaActive;
            }
          } catch (e) {}

          return JSON.stringify(out);
        })();
    """.trimIndent()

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
