package com.museai.container

/**
 * 1.4.0-bos "ketuk pintu" — page-side observer JS.
 *
 * Pure Kotlin string building (no Android) so unit tests
 * can pin the host guard, multi-signal generating
 * detection, debounce and cleanup offline. Still
 * UNVERIFIED-LIVE against the current muse.ai / Gemini
 * DOM; the native watchdog snapshot is the safety net
 * when a selector misses.
 *
 * Contract: after a verified send, installDoorKnock
 * places ONE MutationObserver (document, subtree) in the
 * driven page. It knocks through
 * MuseContainerBridge.onDoorKnock(token, kind, generating,
 * replyLen, replyHash, taskVisible) when generating
 * starts/stops, the latest reply text changes, the reply
 * has been quiet for STABLE_QUIET_MS, or (throttled)
 * generic DOM activity happens so the courier can check
 * approval cards. It never sends reply/chat text to
 * native: only length + a short hash. The task probe
 * (first chars of the already-sent task) is only used
 * inside the page to answer taskVisible on watchdog
 * snapshots; it is never logged.
 *
 * Guards: exact/subdomain host check on install, on
 * every check and in the stable timer (QC1 M3), token
 * match on remove (a stale wait can never disconnect a
 * newer observer), disconnect + timer cleanup on
 * reinstall/remove, 1.2s debounce with a 4s max wait so
 * streaming mutations cannot starve or flood the bridge
 * (heat: a full snapshot per mutation was too much).
 */
object DoorKnockJs {

    private fun hostGuard(isBoss: Boolean): String = if (isBoss) {
        "(location.hostname==='gemini.google.com'||" +
            "location.hostname.slice(-18)==='.gemini.google.com')"
    } else {
        "(location.hostname==='muse.ai'||" +
            "location.hostname.slice(-8)==='.muse.ai')"
    }

    private fun build(
        template: String,
        isBoss: Boolean,
        tokenJson: String,
        probeJson: String
    ): String = template
        .replace("__HOST_GUARD__", hostGuard(isBoss))
        .replace("__IS_BOSS__", if (isBoss) "true" else "false")
        // Token/probe last: task text may literally contain
        // a placeholder-looking string and must not be
        // rewritten by an earlier substitution.
        .replace("__TOKEN_JSON__", tokenJson)
        .replace("__PROBE_JSON__", probeJson)

    /** Install (or replace) the observer. Returns a code. */
    fun installJs(
        tokenJson: String,
        isBoss: Boolean,
        probeJson: String
    ): String = build(INSTALL_TEMPLATE, isBoss, tokenJson, probeJson)

    /**
     * Watchdog snapshot: reinstalls the observer when the
     * page navigated/reloaded (token missing), then returns
     * JSON {generating:-1|0|1, replyLen, replyHash,
     * replyCount, taskVisible:-1|0|1, hostOk:0|1,
     * installed:"..."}.
     */
    fun snapshotJs(
        tokenJson: String,
        isBoss: Boolean,
        probeJson: String
    ): String = build(SNAPSHOT_TEMPLATE, isBoss, tokenJson, probeJson)

    /**
     * QC3 Major2: PRE-SEND reply snapshot (count + hash
     * only, no observer install, no chat text). Captured
     * before a worker task is sent so a fast reply that
     * finishes before the door-knock observer installs is
     * still provably new against an empty baseline, and so
     * an empty baseline with pre-send nodes present is
     * known-untrusted. hostOk=0 (wrong host) must be
     * treated as unknown by the caller, never as an empty
     * chat.
     */
    fun preSendSnapshotJs(isBoss: Boolean): String =
        build(PRE_SEND_TEMPLATE, isBoss, "''", "''")

    /**
     * Gemini Boss-reply queue observer (moved here from
     * MuseWebViewManager in QC3 so its identity/busy-retry
     * contract is unit-testable pure string building; the
     * page behaviour is unchanged apart from the QC3
     * Major1/Minor3 fixes inside).
     */
    fun geminiObserverJs(): String =
        GEMINI_OBSERVER_TEMPLATE.replace(
            "__PROBE__", generatingProbeJs(isBoss = true)
        )

    /** Remove only when [tokenJson] owns the observer. */
    fun removeJs(tokenJson: String): String =
        REMOVE_TEMPLATE.replace("__TOKEN_JSON__", tokenJson)

    /**
     * Strong generating probe shared by send verification,
     * home status, the knock observer and the Gemini
     * queue observer (QC1 M5/M6). Boss wrong-host returns
     * null (unknown); worker wrong-host returns false,
     * preserving the previous caller contracts.
     *
     * QC1 M6 narrowing: substring matches alone are not
     * proof. A signal must be visible through its whole
     * ancestor chain (display/visibility/opacity/clip/
     * aria-hidden, walked to the document root — QC2-3:
     * no depth cap that lets a deeply-nested hidden
     * ancestor pass) and intersect the viewport, and be
     * specific to generation: an anchored Stop/Berhenti
     * button near the composer, a token-boundary
     * stop/generating/streaming/typing testid or class
     * token in a chat/composer context, aria-busy on a
     * composer/response container (never <main> itself),
     * an anchored activity status phrase, or a progressbar
     * explicitly labelled as response generation. A
     * generic progressbar or aria-live region is never
     * sole proof of generating (and therefore never sole
     * proof of SENT). QC2-3: bare Cancel/Batalkan in a
     * form/footer is a dialog/form button, not generation
     * — cancel words need a generation label AND composer
     * context; the exact hatch-composer stop testid is
     * exempt from the viewport check only (composer can
     * sit below the fold on a virtual display), never
     * from ancestor visibility.
     */
    fun generatingJs(isBoss: Boolean): String =
        build(GENERATING_TEMPLATE, isBoss, "''", "''")

    /**
     * The dkVisible/dkGenerating function definitions, for
     * embedding in other page observers (Gemini queue
     * observer) so every busy check uses the same
     * visible-only multi-signal probe (QC1 M5).
     */
    fun generatingProbeJs(isBoss: Boolean): String =
        build(PROBE_JS, isBoss, "''", "''")

    private val PROBE_JS = """
        function dkVisible(el,allowOffViewport){
          if(!el||!el.getBoundingClientRect)return false;
          var r=el.getBoundingClientRect();
          if(r.width<=0||r.height<=0)return false;
          var vw=window.innerWidth||0;
          var vh=window.innerHeight||0;
          if(!allowOffViewport&&vw>0&&vh>0&&
             (r.bottom<=0||r.right<=0||
              r.left>=vw||r.top>=vh))return false;
          var node=el;
          while(node&&node!==document){
            if(node.getAttribute&&
               node.getAttribute('aria-hidden')==='true'){
              return false;
            }
            var st=window.getComputedStyle?
              window.getComputedStyle(node):null;
            if(st){
              if(st.display==='none'||
                 st.visibility==='hidden'||
                 st.visibility==='collapse'||
                 parseFloat(st.opacity||'1')<=0.01){
                return false;
              }
              if(node!==el&&
                 (st.overflow==='hidden'||
                  st.overflow==='clip'||
                  st.overflowX==='hidden'||
                  st.overflowY==='hidden')&&
                 node.getBoundingClientRect){
                var ar=node.getBoundingClientRect();
                if(ar.width>0&&ar.height>0&&
                   (r.bottom<=ar.top||r.top>=ar.bottom||
                    r.right<=ar.left||r.left>=ar.right)){
                  return false;
                }
              }
            }
            node=node.parentElement;
          }
          return true;
        }
        function dkTokens(value){
          return (value||'').toLowerCase()
            .split(/[^a-z0-9]+/).filter(function(t){
              return t.length>0;
            });
        }
        function dkHasToken(value,words){
          var tokens=dkTokens(value);
          for(var i=0;i<tokens.length;i++){
            if(words.indexOf(tokens[i])>=0)return true;
          }
          return false;
        }
        function dkNearComposer(el){
          return !!(el.closest&&el.closest(
            'form,footer,[data-hatch-composer-root],'+
            '[data-testid*="composer" i],'+
            '[class*="composer" i]'));
        }
        function dkInChatContext(el){
          return dkNearComposer(el)||!!(el.closest&&
            el.closest(
              'main,model-response,message-content,'+
              '[data-message-item],[role="log"],'+
              '[role="main"]'));
        }
        function dkBusyContext(el){
          if(!el||!el.getAttribute)return false;
          var tag=(el.tagName||'').toUpperCase();
          if(tag==='MAIN'||el.getAttribute('role')==='main'){
            return false;
          }
          if(dkNearComposer(el))return true;
          if(el.closest&&el.closest(
               'model-response,message-content,'+
               '[data-message-item]'))return true;
          var ctx=(el.getAttribute('data-testid')||'')+' '+
            (el.getAttribute('class')||'');
          return dkHasToken(ctx,
            ['composer','response','message']);
        }
        function dkGenerating(){
          if(!__HOST_GUARD__)return null;
          var exact=document.querySelectorAll(
            '[data-testid="hatch-composer-stop-button"]');
          for(var e=0;e<exact.length;e++){
            if(dkVisible(exact[e],true))return true;
          }
          var btns=document.querySelectorAll(
            'form button,footer button,'+
            '[data-hatch-composer-root] button,'+
            'button[aria-label*="stop" i],'+
            'button[aria-label*="berhenti" i],'+
            'button[aria-label*="hentikan" i],'+
            'button[aria-label*="cancel" i],'+
            'button[aria-label*="batalkan" i],'+
            '[role="button"][aria-label*="stop" i],'+
            '[role="button"][aria-label*="berhenti" i],'+
            '[role="button"][aria-label*="cancel" i],'+
            '[role="button"][aria-label*="batalkan" i]');
          for(var b=0;b<btns.length&&b<200;b++){
            var el=btns[b];
            var label='';
            if(el.getAttribute){
              label=(el.getAttribute('aria-label')||
                el.getAttribute('title')||'').trim();
            }
            if(!label){
              label=(el.textContent||'').replace(/\s+/g,' ')
                .trim().slice(0,40);
            }
            var bareStop=/^(stop|berhenti|hentikan)$/i
              .test(label);
            var genLabel=
              /^(stop|berhenti|hentikan|batalkan|cancel)\s+(generation|generating|respons|respon|jawaban|proses|menghasilkan)$/i.test(label)||
              /^(berhenti menghasilkan)$/i.test(label);
            if((bareStop||genLabel)&&dkNearComposer(el)&&
               dkVisible(el))return true;
          }
          var testids=document.querySelectorAll(
            '[data-testid*="stop" i],'+
            '[data-testid*="generating" i],'+
            '[data-testid*="streaming" i],'+
            '[data-testid*="typing" i]');
          for(var t=0;t<testids.length&&t<100;t++){
            var tid=testids[t].getAttribute?
              testids[t].getAttribute('data-testid'):'';
            if(dkHasToken(tid,
                 ['stop','generating','streaming','typing'])&&
               dkInChatContext(testids[t])&&
               dkVisible(testids[t]))return true;
          }
          var busy=document.querySelectorAll('[aria-busy="true"]');
          for(var u=0;u<busy.length&&u<60;u++){
            var bel=busy[u];
            if(dkBusyContext(bel)&&dkVisible(bel)){
              return true;
            }
          }
          var classes=document.querySelectorAll(
            '[class*="streaming" i],[class*="generating" i],'+
            '[class*="typing" i]');
          for(var c=0;c<classes.length&&c<100;c++){
            var cel=classes[c];
            var cls=cel.getAttribute?
              cel.getAttribute('class'):'';
            if(dkHasToken(cls,
                 ['streaming','generating','typing'])&&
               dkInChatContext(cel)&&dkVisible(cel)){
              return true;
            }
          }
          var bars=document.querySelectorAll(
            '[role="progressbar"]');
          for(var p=0;p<bars.length&&p<40;p++){
            var pel=bars[p];
            var plabel=pel.getAttribute?
              ((pel.getAttribute('aria-label')||'')+' '+
               (pel.getAttribute('title')||'')+' '+
               (pel.getAttribute('data-testid')||'')):'';
            if(dkHasToken(plabel,
                 ['generating','generation','response',
                  'respons','jawaban','menghasilkan'])&&
               dkInChatContext(pel)&&dkVisible(pel)){
              return true;
            }
          }
          var live=document.querySelectorAll(
            '[aria-live],[role="status"]');
          for(var l=0;l<live.length&&l<60;l++){
            var lt=(live[l].textContent||'')
              .replace(/\s+/g,' ').trim();
            if(lt.length>0&&lt.length<=40&&
               /^(thinking|berpikir|memproses|working|menulis|generating|menghasilkan|sedang (berpikir|memproses|menulis|menghasilkan))[\.…]*$/i.test(lt)&&
               dkVisible(live[l]))return true;
          }
          return false;
        }
    """.trimIndent()

    private val SHARED_JS = """
        var dkToken=__TOKEN_JSON__;
        var dkProbe=(__PROBE_JSON__||'').replace(/\s+/g,' ').trim();
        __PROBE__
        function dkReplyNodes(){
          if(!__HOST_GUARD__)return [];
          var nodes;
          if(__IS_BOSS__){
            nodes=document.querySelectorAll('model-response');
            if(!nodes.length){
              nodes=document.querySelectorAll('message-content');
            }
            if(!nodes.length){
              nodes=document.querySelectorAll('.model-response-text');
            }
          }else{
            nodes=document.querySelectorAll(
              '[aria-label*="Assistant message" i],'+
              '[data-testid*="assistant-message" i],'+
              '[data-message-item][data-message-role="assistant"]');
          }
          return nodes;
        }
        function dkReplyText(){
          var nodes=dkReplyNodes();
          if(!nodes.length)return '';
          var last=nodes[nodes.length-1];
          return last&&last.innerText?last.innerText.trim():'';
        }
        function dkHash(t){
          var sample=t.length>2304?
            t.slice(0,256)+'\n'+t.slice(-2048):t;
          var h=5381;
          for(var i=0;i<sample.length;i++){
            h=((h<<5)+h+sample.charCodeAt(i))>>>0;
          }
          return t.length+':'+h.toString(16);
        }
        function dkSnapshot(includeVisible){
          var nodes=dkReplyNodes();
          var last=nodes.length?nodes[nodes.length-1]:null;
          var text=last&&last.innerText?
            last.innerText.trim():'';
          var gen=dkGenerating();
          var visible=-1;
          if(includeVisible&&dkProbe){
            // Heat (QC2 minor): textContent avoids the
            // layout innerText forces, and only the tail
            // is scanned — the sent task sits near the
            // end of the chat, not in old history.
            var body=document.body?
              (document.body.textContent||''):'';
            var norm=body.slice(-200000)
              .replace(/\s+/g,' ');
            visible=norm.indexOf(dkProbe)>=0?1:0;
          }
          return {
            generating:gen===null?-1:(gen?1:0),
            replyLen:text.length,
            replyHash:dkHash(text),
            replyCount:nodes.length,
            taskVisible:visible,
            // QC3 Major2: wrong host also yields count 0 /
            // empty hash; hostOk lets native tell a real
            // empty chat from an unreadable page.
            hostOk:__HOST_GUARD__?1:0
          };
        }
        function dkEmit(kind,snap){
          if(window.MuseContainerBridge&&
             window.MuseContainerBridge.onDoorKnock){
            window.MuseContainerBridge.onDoorKnock(
              dkToken,kind,snap.generating,snap.replyLen,
              snap.replyHash,snap.taskVisible);
          }
        }
        function dkInstall(){
          if(!__HOST_GUARD__)return 'WRONG_HOST';
          var old=window.__doorKnock;
          if(old&&old.token===dkToken)return 'ALREADY';
          if(old){
            try{old.observer&&old.observer.disconnect();}
            catch(e){}
            if(old.timer)clearTimeout(old.timer);
            if(old.stableTimer)clearTimeout(old.stableTimer);
          }
          var snap=dkSnapshot(false);
          var st={
            token:dkToken,
            lastHash:snap.replyHash,
            lastGen:snap.generating,
            lastActivity:0,
            timer:null,
            stableTimer:null,
            pendingSince:0,
            observer:null
          };
          window.__doorKnock=st;
          function scheduleStable(hash,retries){
            // QC3 Minor3: bounded backoff while generating
            // is on/unknown (mirrors
            // DoorKnockLogic.stableRetryDelayMs: 4s, 8s,
            // 16s, 30s cap, stop after 40 attempts). A
            // reply change resets retries to 0; after the
            // cap the native 45s watchdog is the safety
            // net instead of a 4s snapshot loop forever.
            var attempt=retries||0;
            if(attempt>=40)return;
            if(st.stableTimer)clearTimeout(st.stableTimer);
            var delay=Math.min(30000,
              4000*Math.pow(2,Math.min(attempt,3)));
            st.stableTimer=setTimeout(function(){
              if(window.__doorKnock!==st)return;
              if(!__HOST_GUARD__)return;
              var s=dkSnapshot(false);
              if(s.replyHash!==hash){
                st.lastHash=s.replyHash;
                dkEmit('REPLY_CHANGED',s);
                scheduleStable(s.replyHash,0);
                return;
              }
              if(s.generating!==0){
                scheduleStable(hash,attempt+1);
                return;
              }
              if(s.replyLen<=0)return;
              dkEmit('REPLY_STABLE',s);
            },delay);
          }
          function check(){
            if(window.__doorKnock!==st)return;
            if(!__HOST_GUARD__)return;
            var s=dkSnapshot(false);
            if(s.generating===1&&st.lastGen!==1){
              dkEmit('GENERATING_STARTED',s);
            }
            if(s.generating===0&&st.lastGen===1){
              dkEmit('GENERATING_STOPPED',s);
            }
            st.lastGen=s.generating;
            if(s.replyHash!==st.lastHash){
              st.lastHash=s.replyHash;
              dkEmit('REPLY_CHANGED',s);
              scheduleStable(s.replyHash,0);
              return;
            }
            var now=Date.now();
            if(now-st.lastActivity>=10000){
              st.lastActivity=now;
              dkEmit('ACTIVITY',s);
            }
          }
          var observer=new MutationObserver(function(){
            var now=Date.now();
            if(!st.pendingSince)st.pendingSince=now;
            if(st.timer)clearTimeout(st.timer);
            var wait=Math.min(1200,
              Math.max(0,4000-(now-st.pendingSince)));
            st.timer=setTimeout(function(){
              st.timer=null;
              st.pendingSince=0;
              check();
            },wait);
          });
          observer.observe(document,{
            childList:true,
            subtree:true,
            characterData:true,
            attributes:true,
            attributeFilter:[
              'aria-label','aria-busy','data-testid'
            ]
          });
          st.observer=observer;
          dkEmit('INSTALLED',snap);
          if(snap.generating===1){
            dkEmit('GENERATING_STARTED',snap);
          }
          return 'INSTALLED';
        }
    """.trimIndent().replace("__PROBE__", PROBE_JS)

    private val INSTALL_TEMPLATE = """
        (function(){
        __SHARED__
          return dkInstall();
        })()
    """.trimIndent().replace("__SHARED__", SHARED_JS)

    private val SNAPSHOT_TEMPLATE = """
        (function(){
        __SHARED__
          var installed=dkInstall();
          var snap=dkSnapshot(true);
          snap.installed=installed;
          return JSON.stringify(snap);
        })()
    """.trimIndent().replace("__SHARED__", SHARED_JS)

    private val GENERATING_TEMPLATE = """
        (function(){
        __SHARED__
          var g=dkGenerating();
          return __IS_BOSS__?g:(g===true);
        })()
    """.trimIndent().replace("__SHARED__", SHARED_JS)

    private val PRE_SEND_TEMPLATE = """
        (function(){
        __SHARED__
          return JSON.stringify(dkSnapshot(false));
        })()
    """.trimIndent().replace("__SHARED__", SHARED_JS)

    // Gemini Boss-reply queue observer. Mirrors the Muse
    // extended observer pattern, but only reads the latest
    // model response and reports its FULL text to
    // MuseContainerBridge.onBossReplyFull. It fires at most
    // once per text change, after 4s of DOM quiet (aligned
    // with the door-knock stable window, QC1 M5) and only
    // when the shared visible-only multi-signal generating
    // probe says Gemini is not busy, so a mid-stream pause
    // never queues a partial TUGAS/verdict. It does NOT
    // baseline away a reply that finishes quickly: the 2.5s
    // settle only delays the first emit, it never sets the
    // "last seen" text, so a reply that finished within
    // 2.5s is still emitted (once) when the page settles,
    // and a pre-existing TUGAS reply is emitted when the
    // Boss WebView opens. The last-key guard (identity +
    // count + text) prevents re-emitting the same reply
    // repeatedly while still emitting a new reply with
    // identical text. It never sends anything and never
    // forwards casual chat.
    private val GEMINI_OBSERVER_TEMPLATE = """
        (function() {
          if (!(location.hostname === 'gemini.google.com' || location.hostname.slice(-18) === '.gemini.google.com')) return;
          if (window.__geminiBossObserverInstalled) return;
          window.__geminiBossObserverInstalled = true;
          window.__geminiBossLastKey = '';
          window.__geminiBossSettled = false;
          var timer = null;
          var lastMutationAt = 0;
          var busyRetries = 0;
          __PROBE__
          function scheduleBusyRetry() {
            // QC3 Minor3: bounded backoff while generating
            // is on/unknown (mirrors
            // DoorKnockLogic.stableRetryDelayMs: 4s, 8s,
            // 16s, 30s cap, stop after 40 attempts). A DOM
            // mutation does NOT reset busyRetries (a page
            // mutating forever must not re-arm the loop);
            // after the cap each mutation burst gets one
            // emit check, and generating=false resets.
            if (busyRetries >= 40) return;
            var delay = Math.min(30000,
              4000 * Math.pow(2, Math.min(busyRetries, 3)));
            busyRetries++;
            if (timer) clearTimeout(timer);
            timer = setTimeout(maybeEmit, delay);
          }
          function maybeEmit() {
            if (!window.__geminiBossSettled) return;
            // QC1 M5: never emit a still-streaming reply.
            // The busy check is the same visible-only
            // multi-signal probe as the door-knock observer
            // and the quiet window matches the 4s stable
            // window — a 1.5s debounce could queue a partial
            // reply during a mid-stream pause.
            try {
              if (dkGenerating() !== false) {
                scheduleBusyRetry();
                return;
              }
            } catch (e) {
              scheduleBusyRetry();
              return;
            }
            busyRetries = 0;
            if (lastMutationAt) {
              var quietFor = Date.now() - lastMutationAt;
              if (quietFor < 4000) {
                if (timer) clearTimeout(timer);
                timer = setTimeout(maybeEmit, 4000 - quietFor);
                return;
              }
            }
            var nodes;
            try {
              nodes = document.querySelectorAll('model-response');
              if (!nodes.length) {
                nodes = document.querySelectorAll('message-content');
              }
              if (!nodes.length) {
                nodes = document.querySelectorAll('.model-response-text');
              }
            } catch (e) { return; }
            if (!nodes.length) return;
            var last = nodes[nodes.length - 1];
            var text = last && last.innerText ? last.innerText.trim() : '';
            if (!text) return;
            // QC2-2 stable position identity, QC3 Major1:
            // hash of the last user message PRECEDING this
            // reply node in document order — not the last
            // user message in the whole document. After a
            // new prompt/summary is sent, the newest
            // user-query sits AFTER the old reply; hashing
            // that one gave the old reply a fresh identity
            // and native classified the re-emit as
            // NEW_IDENTICAL (verdict refreshed / revision
            // re-queued). compareDocumentPosition: bit 2
            // (PRECEDING) on last-vs-user means the user
            // node precedes the reply; bit 4 (FOLLOWING)
            // means it follows the reply. Lazy history /
            // fallback-selector count rises keep the same
            // preceding user message, so native classifies
            // them REEMIT_OLD; a new prompt that produced
            // this reply changes the hash. Only the len:hex
            // hash leaves the page. UNVERIFIED-LIVE
            // selectors; a miss sends '' and native falls
            // back to send evidence.
            var identity = '';
            try {
              var users = document.querySelectorAll(
                'user-query,[data-test-id="user-query"],' +
                '.user-query-container');
              var preceding = null;
              var followingExists = false;
              for (var ui = 0; ui < users.length; ui++) {
                var pos = 0;
                try {
                  pos = last.compareDocumentPosition(users[ui]);
                } catch (e2) { pos = 0; }
                if (pos & 2) {
                  preceding = users[ui];
                } else if (pos & 4) {
                  followingExists = true;
                }
              }
              if (!preceding && followingExists) {
                // QC3 Major1: every user message found is
                // AFTER this reply (a newer prompt is
                // waiting for its own reply) and none
                // precedes it, so this reply's position
                // identity cannot be proven. Suppress the
                // emit without touching the last key; the
                // new reply's arrival mutates the DOM and
                // re-arms maybeEmit with a preceding user.
                return;
              }
              if (preceding) {
                var ut = preceding.innerText ?
                  preceding.innerText.trim() : '';
                if (ut) {
                  var sample = ut.length > 2304 ?
                    ut.slice(0, 256) + '\n' +
                      ut.slice(-2048) : ut;
                  var h = 5381;
                  for (var i = 0; i < sample.length; i++) {
                    h = ((h << 5) + h +
                      sample.charCodeAt(i)) >>> 0;
                  }
                  identity = ut.length + ':' +
                    h.toString(16);
                }
              }
            } catch (e) { identity = ''; }
            // Key includes identity + count so a NEW reply
            // with identical text still emits, while
            // re-emitting the same pre-existing reply after
            // a restart does not queue twice — native
            // de-duplication decides fresh vs re-emit,
            // never the count alone.
            var key = identity + '\n' + nodes.length +
              '\n' + text;
            if (key === window.__geminiBossLastKey) return;
            window.__geminiBossLastKey = key;
            if (window.MuseContainerBridge && window.MuseContainerBridge.onBossReplyFull) {
              window.MuseContainerBridge.onBossReplyFull(text, nodes.length, identity);
            }
          }
          function attachObserver() {
            // Heat fix (1.3.2-bos): observe the document
            // itself, not body. Body/html replacements are
            // childList mutations under the document, so
            // this observer survives SPA swaps by itself.
            // Emitting still happens only via the debounced
            // path (4s of quiet, QC1 M5) and the 2.5s settle
            // emit below (still quiet/busy gated in
            // maybeEmit) — never mid-stream.
            var target = document;
            if (!target) return;
            if (window.__geminiBossObserverTarget === target && window.__geminiBossObserver) return;
            if (window.__geminiBossObserver) { try { window.__geminiBossObserver.disconnect(); } catch (e) {} }
            var observer = new MutationObserver(function() {
              lastMutationAt = Date.now();
              if (timer) clearTimeout(timer);
              timer = setTimeout(maybeEmit, 4000);
            });
            observer.observe(target, { childList: true, subtree: true, characterData: true });
            window.__geminiBossObserver = observer;
            window.__geminiBossObserverTarget = target;
          }
          setTimeout(function() {
            window.__geminiBossSettled = true;
            // Emit the pre-existing reply (e.g. a TUGAS
            // reply written before this WebView opened)
            // once, instead of baselining it away.
            maybeEmit();
          }, 2500);
          attachObserver();
        })();
    """.trimIndent()

    private val REMOVE_TEMPLATE = """
        (function(){
          var st=window.__doorKnock;
          if(!st||st.token!==__TOKEN_JSON__)return 'STALE';
          try{st.observer&&st.observer.disconnect();}catch(e){}
          if(st.timer)clearTimeout(st.timer);
          if(st.stableTimer)clearTimeout(st.stableTimer);
          window.__doorKnock=null;
          return 'REMOVED';
        })()
    """.trimIndent()
}
