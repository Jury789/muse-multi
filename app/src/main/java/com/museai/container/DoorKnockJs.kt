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
        GEMINI_OBSERVER_TEMPLATE
            .replace(
                "__PROBE__", generatingProbeJs(isBoss = true)
            )
            .replace("__CANONICAL__", CANONICAL_JS)

    /**
     * QC1-3: the ONE canonical reply-text extraction,
     * shared by every JS path that reads a reply or a
     * preceding user message (Gemini observer emit, Boss
     * snapshot, door-knock snapshot, last-reply reads for
     * Boss and workers). Layout-independent DOM walk:
     * block elements become line breaks, script/style/
     * button/aria-hidden/hidden/display:none subtrees are
     * skipped, code indentation inside PRE is preserved.
     * Attached (hosted, alpha 0), detached and on-screen
     * pages therefore yield byte-identical text, hash and
     * identity for the same reply — innerText vs
     * textContent no longer splits de-duplication.
     */
    fun canonicalTextJs(): String = CANONICAL_JS

    private val CANONICAL_JS = """
        function dkCanonicalText(el){
          if(!el)return '';
          var out=[];
          var last='';
          function push(t){
            if(!t)return;
            out.push(t);
            last=t;
          }
          function walk(node,inPre){
            if(!node)return;
            if(node.nodeType===3){
              var v=node.nodeValue||'';
              // QC2 M2: PRE newlines are sentinel-marked
              // so the blank-run collapse below can never
              // eat blank lines inside code.
              if(inPre)v=v.split('\n').join('\uE000');
              push(v);
              return;
            }
            if(node.nodeType!==1)return;
            var tag=(node.tagName||'').toUpperCase();
            if(tag==='SCRIPT'||tag==='STYLE'||
               tag==='NOSCRIPT'||tag==='SVG'||
               tag==='BUTTON'||tag==='SELECT'||
               tag==='TEXTAREA'||tag==='INPUT')return;
            if(node.getAttribute){
              if(node.getAttribute('aria-hidden')==='true'){
                return;
              }
              if(node.hasAttribute&&
                 node.hasAttribute('hidden'))return;
              var st=node.getAttribute('style')||'';
              if(/display\s*:\s*none/i.test(st)||
                 /visibility\s*:\s*hidden/i.test(st)){
                return;
              }
              // QC2 M2: common hidden utility classes.
              // Exact class tokens only, so a class like
              // "hidden md:block" still skips (narrow
              // virtual display) while "unhidden" or
              // "overflow-hidden" never match.
              var cls=(node.getAttribute('class')||'')
                .toLowerCase().split(/\s+/);
              for(var ci=0;ci<cls.length;ci++){
                if(cls[ci]==='hidden'||
                   cls[ci]==='invisible'||
                   cls[ci]==='sr-only'||
                   cls[ci]==='visually-hidden')return;
              }
            }
            if(tag==='BR'){push('\n');return;}
            var pre=inPre||tag==='PRE';
            var block=/^(P|DIV|LI|UL|OL|TR|TABLE|H1|H2|H3|H4|H5|H6|PRE|BLOCKQUOTE|SECTION|ARTICLE|HEADER|FOOTER|HR|MODEL-RESPONSE|MESSAGE-CONTENT|USER-QUERY)$/.test(tag);
            if(block)push('\n');
            // QC2 M2: table cells get a separator, or
            // "720x1280" + "24fps" fuse into one token.
            if((tag==='TD'||tag==='TH')&&last&&
               last.slice(-1)!=='\n'&&
               last.slice(-2)!=='| '){
              push(' | ');
            }
            if(tag==='A'&&node.getAttribute){
              // QC2 M2: keep the href. A link whose text
              // is "Unduh MP4" used to lose the URL, and
              // with it the result link Gemini/Ambri need.
              var href=node.getAttribute('href')||'';
              var saved=out;
              var savedLast=last;
              out=[];
              last='';
              var akids=node.childNodes||[];
              for(var ai=0;ai<akids.length;ai++){
                walk(akids[ai],pre);
              }
              var atext=out.join('');
              out=saved;
              last=savedLast;
              push(atext);
              if(/^https?:\/\//i.test(href)&&
                 atext.trim()!==href&&
                 atext.indexOf(href)<0){
                push(atext.trim()?' ('+href+')':href);
              }
              return;
            }
            var kids=node.childNodes||[];
            for(var i=0;i<kids.length;i++)walk(kids[i],pre);
            if(block)push('\n');
          }
          walk(el,false);
          var lines=out.join('')
            .replace(/\u00a0/g,' ').split('\n');
          for(var j=0;j<lines.length;j++){
            lines[j]=lines[j].replace(/[ \t]+$/,'');
          }
          return lines.join('\n')
            .replace(/\n{3,}/g,'\n\n')
            .replace(/^\n+/,'').replace(/\n+$/,'')
            .split('\uE000').join('\n');
        }
        function dkTextHash(t){
          var sample=t.length>2304?
            t.slice(0,256)+'\n'+t.slice(-2048):t;
          var h=5381;
          for(var i=0;i<sample.length;i++){
            h=((h<<5)+h+sample.charCodeAt(i))>>>0;
          }
          return t.length+':'+h.toString(16);
        }
    """.trimIndent()

    /**
     * 1.4.1-bos always-on Boss observer: native snapshot of
     * the latest Gemini reply (text + node count + preceding
     * user identity + generating), read by the debounced
     * native loop while the Boss profile is warm. This is
     * the safety net when the page observer's emit dead-ends
     * (busy-retry exhaustion, identity suppression, paused
     * timers): the reply persists in the chat, so a stable
     * snapshot feeds the same queue/verdict handler a manual
     * command needs. hostOk=0 = wrong host, never an empty
     * chat. Text/identity use the canonical extraction
     * (QC1-3), identical attached or detached.
     */
    fun bossReplySnapshotJs(): String =
        BOSS_SNAPSHOT_TEMPLATE
            .replace(
                "__PROBE__", generatingProbeJs(isBoss = true)
            )
            .replace("__CANONICAL__", CANONICAL_JS)

    /**
     * QC2 minor (heat): LIGHT poke only. The old poke
     * re-sent the whole ~17k observer script every native
     * tick even when the observer was alive. This returns
     * "POKED" when a live observer took the poke, or
     * "NEED_INSTALL" when the caller must send the full
     * [geminiObserverJs] once (SPA swap / dead observer).
     */
    fun bossObserverPokeJs(): String =
        "(function(){try{" +
            "if(window.__geminiBossObserverInstalled&&" +
            "window.__geminiBossObserver&&" +
            "window.__geminiBossPoke){" +
            "window.__geminiBossPoke();return 'POKED';}" +
            "return 'NEED_INSTALL';" +
            "}catch(e){return 'NEED_INSTALL';}})();"

    /**
     * QC2 M1: clear page-side bound evidence. Native
     * consumption/clear used to null only the native copy;
     * the page copy survived, was re-adopted by the next
     * snapshot tick, and a lazy-load count rise re-queued
     * a cleared reply. Small standalone script: works
     * even when the observer itself is gone.
     */
    fun clearBossEvidenceJs(): String =
        "(function(){try{" +
            "if(window.__geminiBossClearEvidence){" +
            "window.__geminiBossClearEvidence();}" +
            "window.__geminiBossEvidence=null;" +
            "return 'CLEARED';" +
            "}catch(e){return 'ERROR';}})();"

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
        __CANONICAL__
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
          // QC1-3: canonical extraction on every path.
          return dkCanonicalText(nodes[nodes.length-1]);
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
          var text=dkCanonicalText(last);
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
    """.trimIndent()
        .replace("__CANONICAL__", CANONICAL_JS)
        .replace("__PROBE__", PROBE_JS)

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
    // once per text change, after DOM quiet (4s casual,
    // 12s when the text carries TUGAS/verdict — QC1-2
    // false-negative generating probe mitigation) and only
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
    //
    // QC1-1: manual-send evidence is bound to the reply
    // baseline (identity/count/text hash) captured when
    // generating was first seen, expires 20 minutes after
    // generating was last seen, and is only reported for a
    // reply provably after that baseline. Unknown probe
    // state never arms evidence. QC1-5: busy-retry while
    // truly generating backs off to 60s with no attempt
    // cap (a >10-minute hang still emits when it clears);
    // unknown-probe retry and identity-suppression retry
    // back off and STOP after 12 attempts until the next
    // mutation/poke, instead of probing forever.
    private val GEMINI_OBSERVER_TEMPLATE = """
        (function() {
          if (!(location.hostname === 'gemini.google.com' || location.hostname.slice(-18) === '.gemini.google.com')) return;
          // 1.4.1: reinstall when the flag survived but the
          // observer/poke did not (SPA swap, partial teardown);
          // a healthy install is left untouched. Last key,
          // settled state and bound evidence survive a
          // reinstall so the same reply is never re-emitted
          // as fresh and evidence is never re-based.
          if (window.__geminiBossObserverInstalled &&
              window.__geminiBossObserver &&
              window.__geminiBossPoke) return;
          var wasInstalled =
            !!window.__geminiBossObserverInstalled;
          window.__geminiBossObserverInstalled = true;
          if (!wasInstalled) {
            window.__geminiBossLastKey = '';
            window.__geminiBossSettled = false;
            window.__geminiBossEvidence = null;
          }
          var timer = null;
          // QC2 minor: mutation time survives reinstall
          // (window), so a poke right after reinstall
          // cannot skip the quiet gate with a reset 0.
          // A reinstall with no recorded mutation treats
          // install time as the last mutation: the page
          // was already being observed, its quiet state
          // is unknown, never proven quiet.
          var lastMutationAt =
            window.__geminiBossLastMutationAt || 0;
          if (wasInstalled && !lastMutationAt) {
            lastMutationAt = Date.now();
            window.__geminiBossLastMutationAt =
              lastMutationAt;
          }
          var busyRetries = 0;
          var unknownRetries = 0;
          var suppressionRetries = 0;
          var lastGenCheckAt = 0;
          var EVIDENCE_TTL_MS = 20 * 60 * 1000;
          var MAX_UNKNOWN_RETRIES = 12;
          var MAX_SUPPRESSION_RETRIES = 12;
          __CANONICAL__
          __PROBE__
          function replyNodes() {
            var nodes = document.querySelectorAll(
              'model-response');
            if (!nodes.length) {
              nodes = document.querySelectorAll(
                'message-content');
            }
            if (!nodes.length) {
              nodes = document.querySelectorAll(
                '.model-response-text');
            }
            return nodes;
          }
          // Latest reply + preceding-user identity, all
          // canonical (QC1-3). Identity is the hash of the
          // last user message PRECEDING this reply node in
          // document order (QC3 Major1): after a new prompt
          // is sent, the newest user-query sits AFTER the
          // old reply; hashing that one gave the old reply
          // a fresh identity. suppressed=1 when every user
          // message follows the reply and none precedes it:
          // position cannot be proven yet.
          function lastReplyInfo() {
            var nodes;
            try { nodes = replyNodes(); }
            catch (e) { return null; }
            if (!nodes.length) return null;
            var last = nodes[nodes.length - 1];
            var text = dkCanonicalText(last);
            var identity = '';
            var suppressed = 0;
            try {
              var users = document.querySelectorAll(
                'user-query,[data-test-id="user-query"],' +
                '.user-query-container');
              var preceding = null;
              var followingExists = false;
              for (var ui = 0; ui < users.length; ui++) {
                var pos = 0;
                try {
                  pos = last.compareDocumentPosition(
                    users[ui]);
                } catch (e2) { pos = 0; }
                if (pos & 2) {
                  preceding = users[ui];
                } else if (pos & 4) {
                  followingExists = true;
                }
              }
              if (!preceding && followingExists) {
                suppressed = 1;
              }
              if (preceding) {
                var ut = dkCanonicalText(preceding);
                if (ut) identity = dkTextHash(ut);
              }
            } catch (e) { identity = ''; }
            return {
              text: text,
              count: nodes.length,
              identity: identity,
              suppressed: suppressed,
              hash: dkTextHash(text)
            };
          }
          function liveEvidence() {
            var ev = window.__geminiBossEvidence;
            if (!ev) return null;
            if (Date.now() > ev.expiresAt) {
              window.__geminiBossEvidence = null;
              return null;
            }
            return ev;
          }
          // Arm only on a REAL generating sighting, bound
          // to the reply baseline at that moment. Refresh
          // extends expiry, never re-bases onto the
          // streaming partial.
          function armEvidence() {
            var now = Date.now();
            var ev = liveEvidence();
            if (ev) {
              ev.expiresAt = now + EVIDENCE_TTL_MS;
              ev.lastGeneratingAt = now;
              return;
            }
            var info = lastReplyInfo();
            window.__geminiBossEvidence = {
              identity: info ? info.identity : '',
              count: info ? info.count : -1,
              hash: info ? info.hash : '',
              expiresAt: now + EVIDENCE_TTL_MS,
              lastGeneratingAt: now
            };
          }
          function evidenceApplies(info) {
            var ev = liveEvidence();
            if (!ev || !info) return false;
            // QC2 minor: empty baseline (first reply in
            // a fresh chat) still applies to that reply.
            if (!ev.identity && !ev.hash &&
                ev.count <= 0 && info.count >= 1 &&
                info.hash) return true;
            if (ev.identity && info.identity &&
                info.identity !== ev.identity) return true;
            if (ev.count >= 0 &&
                info.count > ev.count) return true;
            return !!info.hash && !!ev.hash &&
              info.hash !== ev.hash &&
              (!info.identity || !ev.identity ||
               info.identity === ev.identity) &&
              info.count >= ev.count;
          }
          function isBaselineReply(info) {
            var ev = liveEvidence();
            if (!ev || !info) return false;
            return !!info.hash && info.hash === ev.hash &&
              info.count === ev.count &&
              (!info.identity || !ev.identity ||
               info.identity === ev.identity);
          }
          function scheduleRetry(delay) {
            if (timer) clearTimeout(timer);
            timer = setTimeout(maybeEmit, delay);
          }
          function scheduleBusyRetry(generatingTrue) {
            if (generatingTrue) {
              // Real generating: evidence + patient retry
              // (4s..60s backoff, no cap — a long Gemini
              // hang must still emit when it clears).
              armEvidence();
              unknownRetries = 0;
              var delay = Math.min(60000,
                4000 * Math.pow(2,
                  Math.min(busyRetries, 4)));
              busyRetries++;
              scheduleRetry(delay);
              return;
            }
            // Unknown probe: NO evidence, bounded retry.
            // A persistently unreadable page stops probing
            // until the next mutation/poke re-arms it; the
            // native snapshot loop is the safety net.
            unknownRetries++;
            if (unknownRetries > MAX_UNKNOWN_RETRIES) {
              return;
            }
            scheduleRetry(Math.min(30000,
              4000 * Math.pow(2,
                Math.min(unknownRetries - 1, 3))));
          }
          function maybeEmit() {
            if (!window.__geminiBossSettled) return;
            var gen = null;
            try { gen = dkGenerating(); }
            catch (e) { gen = null; }
            if (gen !== false) {
              scheduleBusyRetry(gen === true);
              return;
            }
            busyRetries = 0;
            unknownRetries = 0;
            var info = lastReplyInfo();
            if (!info || !info.text) return;
            if (info.suppressed) {
              // Position unprovable yet: bounded backoff,
              // then stop until mutation/poke (QC1-5).
              suppressionRetries++;
              if (suppressionRetries >
                  MAX_SUPPRESSION_RETRIES) {
                return;
              }
              scheduleRetry(Math.min(30000,
                4000 * Math.pow(2,
                  Math.min(suppressionRetries - 1, 3))));
              return;
            }
            suppressionRetries = 0;
            // Generating ended and the latest reply is
            // still the evidence baseline: no new reply
            // was produced. Clear evidence so it cannot
            // later bless a lazy-load re-emit (QC1-1).
            if (isBaselineReply(info)) {
              window.__geminiBossEvidence = null;
            }
            if (lastMutationAt) {
              var hasTaskOrVerdict =
                /TUGAS\s*:/i.test(info.text) ||
                /(^|\n)\s*(STATUS\s*:\s*)?(LOLOS|REVISI|DITAHAN)\b/i
                  .test(info.text);
              var quietNeeded = hasTaskOrVerdict ? 12000 : 4000;
              var quietFor = Date.now() - lastMutationAt;
              if (quietFor < quietNeeded) {
                scheduleRetry(quietNeeded - quietFor);
                return;
              }
            }
            var key = info.identity + '\n' + info.count +
              '\n' + info.text;
            if (key === window.__geminiBossLastKey) {
              // Already emitted this exact reply: bound
              // evidence for it is spent, never sticky.
              if (evidenceApplies(info)) {
                window.__geminiBossEvidence = null;
              }
              return;
            }
            window.__geminiBossLastKey = key;
            var ev = liveEvidence();
            var applies = evidenceApplies(info);
            if (window.MuseContainerBridge &&
                window.MuseContainerBridge.onBossReplyFull) {
              window.MuseContainerBridge.onBossReplyFull(
                info.text, info.count, info.identity,
                applies ? 1 : 0,
                applies && ev ? ev.identity : '',
                applies && ev ? ev.count : -1,
                applies && ev ? ev.hash : '');
            }
            if (applies) {
              window.__geminiBossEvidence = null;
            }
          }
          function attachObserver() {
            var target = document;
            if (!target) return;
            if (window.__geminiBossObserverTarget === target && window.__geminiBossObserver) return;
            if (window.__geminiBossObserver) { try { window.__geminiBossObserver.disconnect(); } catch (e) {} }
            var observer = new MutationObserver(function() {
              lastMutationAt = Date.now();
              window.__geminiBossLastMutationAt =
                lastMutationAt;
              // Page moved: bounded retries re-arm.
              unknownRetries = 0;
              suppressionRetries = 0;
              var nowMs = Date.now();
              if (nowMs - lastGenCheckAt >= 3000) {
                lastGenCheckAt = nowMs;
                try {
                  if (dkGenerating() === true) {
                    armEvidence();
                  }
                } catch (e) {}
              }
              if (timer) clearTimeout(timer);
              timer = setTimeout(maybeEmit, 4000);
            });
            observer.observe(target, {
              childList: true, subtree: true,
              characterData: true, attributes: true,
              attributeFilter: [
                'aria-label', 'aria-busy', 'data-testid'
              ]
            });
            window.__geminiBossObserver = observer;
            window.__geminiBossObserverTarget = target;
          }
          // Native always-on loop pokes this every tick;
          // maybeEmit stays quiet/busy gated (persisted
          // lastMutationAt, so poke/reinstall cannot skip
          // quiet), so a poke can never queue a partial
          // reply. QC2 minor: a poke does NOT reset the
          // bounded retry caps — only a real mutation
          // re-arms them, or an unreadable page would be
          // probed forever at tick rate. Once a cap is
          // spent the poke is a no-op until mutation; the
          // native snapshot loop is the safety net.
          window.__geminiBossPoke = function() {
            window.__geminiBossSettled = true;
            if (unknownRetries > MAX_UNKNOWN_RETRIES ||
                suppressionRetries >
                  MAX_SUPPRESSION_RETRIES) {
              return;
            }
            maybeEmit();
          };
          // QC2 M1: native consumption/clear removes the
          // page copy too (see clearBossEvidenceJs).
          window.__geminiBossClearEvidence = function() {
            window.__geminiBossEvidence = null;
          };
          setTimeout(function() {
            window.__geminiBossSettled = true;
            maybeEmit();
          }, 2500);
          attachObserver();
        })();
    """.trimIndent()


    // 1.4.1-bos native Boss snapshot (see bossReplySnapshotJs).
    // QC1-3 canonical text/identity; QC1-1 also reports the
    // page-side bound evidence baseline (if live) so the
    // native loop can adopt the earlier baseline instead
    // of arming a later one.
    private val BOSS_SNAPSHOT_TEMPLATE = """
        (function() {
          var hostOk = (location.hostname === 'gemini.google.com' ||
            location.hostname.slice(-18) === '.gemini.google.com');
          if (!hostOk) {
            return JSON.stringify({
              hostOk: 0, text: '', count: 0,
              identity: '', generating: -1
            });
          }
          __CANONICAL__
          __PROBE__
          var nodes = document.querySelectorAll('model-response');
          if (!nodes.length) {
            nodes = document.querySelectorAll('message-content');
          }
          if (!nodes.length) {
            nodes = document.querySelectorAll('.model-response-text');
          }
          var last = nodes.length ? nodes[nodes.length - 1] : null;
          var text = dkCanonicalText(last);
          var identity = '';
          var suppressed = 0;
          try {
            var users = document.querySelectorAll(
              'user-query,[data-test-id="user-query"],' +
              '.user-query-container');
            var preceding = null;
            var followingExists = false;
            if (last) {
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
            }
            if (last && !preceding && followingExists) {
              suppressed = 1;
            }
            if (preceding) {
              var ut = dkCanonicalText(preceding);
              if (ut) identity = dkTextHash(ut);
            }
          } catch (e) { identity = ''; }
          var gen = null;
          try { gen = dkGenerating(); } catch (e) { gen = null; }
          var ev = window.__geminiBossEvidence;
          var evLive = !!ev && Date.now() <= ev.expiresAt;
          return JSON.stringify({
            hostOk: 1,
            text: text,
            count: nodes.length,
            identity: identity,
            suppressed: suppressed,
            generating: gen === null ? -1 : (gen ? 1 : 0),
            evidenceLive: evLive ? 1 : 0,
            evidenceIdentity: evLive ? ev.identity : '',
            evidenceCount: evLive ? ev.count : -1,
            evidenceHash: evLive ? ev.hash : '',
            evidenceExpiresInMs: evLive ?
              Math.max(0, ev.expiresAt - Date.now()) : 0,
            // QC2 minor: age of the last generating
            // sighting (page clock delta), so native can
            // bridge lastGeneratingAtMs without extending
            // the TTL to "now". -1 = unknown (old page).
            evidenceGeneratingAgeMs: evLive &&
              ev.lastGeneratingAt ?
              Math.max(0, Date.now() -
                ev.lastGeneratingAt) : -1
          });
        })()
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
