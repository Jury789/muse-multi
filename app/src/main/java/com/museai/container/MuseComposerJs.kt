package com.museai.container

/**
 * 1.3.5-bos QC tahap 2 (minor 3) — Muse worker composer
 * finding, shared by ready / read / send / click-send /
 * diagnostics, mirroring GeminiComposerJs: hidden, zero-size,
 * disabled, read-only and search-like elements are rejected on
 * every path, so the five paths can never disagree about what
 * "the composer" is. Previously each Muse path used its own
 * bare querySelector chain and would happily type into a
 * hidden/disabled/search textarea.
 *
 * Pure Kotlin string building (no Android) so unit tests can
 * pin the selector set offline. Still UNVERIFIED-LIVE against
 * the current muse.ai DOM; diagnostics report what was found.
 */
object MuseComposerJs {

    val SELECTORS: List<String> = listOf(
        "[data-hatch-composer-root] textarea",
        "textarea[aria-label=\"Message\"]",
        "textarea[aria-label=\"Pesan\"]",
        "[data-lexical-editor=\"true\"]",
        "[data-hatch-composer-root] [contenteditable=\"true\"]",
        "textarea[placeholder*=\"message\" i]",
        "textarea[placeholder*=\"pesan\" i]",
        // Last-resort fallback (pre-1.3.5 behaviour), still
        // subject to every hidden/disabled/search rejection.
        "textarea"
    )

    /** Send-button labels, ID + EN, exact before substring. */
    val SEND_BUTTON_SELECTORS: List<String> = listOf(
        "button[aria-label=\"Send\"]",
        "button[aria-label=\"Kirim\"]",
        "button[aria-label=\"Send message\"]",
        "button[aria-label=\"Kirim pesan\"]",
        "button[data-testid*=\"send\" i]",
        "button.send-button"
    )

    private fun jsStringList(values: List<String>): String =
        values.joinToString(",") { "'" + it.replace("\\", "\\\\").replace("'", "\\'") + "'" }

    fun finderJs(): String = FINDER_TEMPLATE
        .replace("__SELECTORS__", jsStringList(SELECTORS))
        .replace("__SEND_SELECTORS__", jsStringList(SEND_BUTTON_SELECTORS))

    private fun withFinder(template: String): String =
        template.replace("__FINDER__", finderJs())

    fun readyJs(): String = withFinder(READY_TEMPLATE)

    fun textJs(): String = withFinder(TEXT_TEMPLATE)

    /** [promptJson] is an already JSON-quoted string literal. */
    fun sendJs(promptJson: String): String = withFinder(SEND_TEMPLATE)
        .replace("__PROMPT_JSON__", promptJson)

    fun clickSendJs(): String = withFinder(CLICK_SEND_TEMPLATE)

    fun diagnosticsJs(): String = withFinder(DIAGNOSTICS_TEMPLATE)

    /**
     * Latest assistant reply text, host-guarded like every
     * other Muse path (QC tahap 3 minor 6): a profile borrowed
     * for a result link / login page must never report that
     * page's text as a worker reply.
     */
    fun replyJs(): String = REPLY_TEMPLATE

    /**
     * Multi-signal generating probe (1.4.0-bos, see
     * DoorKnockJs): Stop/Berhenti/Hentikan ID+EN buttons,
     * aria-busy, progressbar, generating/streaming/typing
     * indicators and activity status text, visible only.
     * Host-guarded (minor 6): a "Stop" button on some
     * other site is not Muse generating. Wrong host
     * returns false; callers pair it with replyJs() (also
     * empty there), so a wrong-host page can neither
     * prove a send nor settle a reply wait.
     */
    fun generatingJs(): String = DoorKnockJs.generatingJs(isBoss = false)

    // Typing only ever happens on the real Muse host (exact or
    // subdomain), never on a login/result-link page a profile
    // was borrowed for. Diagnostics stay unguarded so the
    // report can name the wrong host.
    private const val HOST_GUARD_JS =
        "(location.hostname==='muse.ai'||" +
            "location.hostname.slice(-8)==='.muse.ai')"

    private val FINDER_TEMPLATE = """
        function isSearchLike(el){
          var type=(el.getAttribute&&el.getAttribute('type'))||'';
          if(type.toLowerCase()==='search') return true;
          var hay=((el.getAttribute&&el.getAttribute('aria-label'))||'')+' '+
            ((el.getAttribute&&el.getAttribute('placeholder'))||'')+' '+
            ((el.getAttribute&&el.getAttribute('name'))||'')+' '+(el.id||'');
          return /search|cari|telusuri/i.test(hay);
        }
        function isEditable(el){
          if(el.readOnly) return false;
          if(el.getAttribute&&el.getAttribute('aria-readonly')==='true') return false;
          if(el.isContentEditable) return true;
          var tag=(el.tagName||'').toUpperCase();
          if(tag==='TEXTAREA') return true;
          if(tag==='INPUT'){
            var t=((el.getAttribute&&el.getAttribute('type'))||'text').toLowerCase();
            return t==='text'||t==='';
          }
          return false;
        }
        function isVisibleChain(el){
          // Reject opacity/display/visibility hidden on the
          // element OR any ancestor (a faded-out wrapper hides
          // the composer just as surely as hiding it directly).
          // QC tahap 3 minor 5: also intersect the element rect
          // with every clipping ancestor (overflow hidden/clip/
          // auto/scroll) and honour clip-path inset(); an
          // element clipped to less than half its size by an
          // ancestor is not usable, however visible it claims
          // to be. A non-inset clip-path (circle/polygon) on an
          // ancestor cannot be proven visible, so it rejects.
          var r=el.getBoundingClientRect();
          var vis={left:r.left,right:r.right,top:r.top,bottom:r.bottom};
          var node=el,depth=0;
          while(node&&depth<16){
            var st=window.getComputedStyle?window.getComputedStyle(node):null;
            if(st&&(st.display==='none'||st.visibility==='hidden'||
                parseFloat(st.opacity||'1')===0)) return false;
            if(st){
              var nr=node.getBoundingClientRect();
              if(node!==el){
                var ox=st.overflowX||st.overflow||'';
                var oy=st.overflowY||st.overflow||'';
                if(/hidden|clip|auto|scroll/.test(ox)){
                  vis.left=Math.max(vis.left,nr.left);
                  vis.right=Math.min(vis.right,nr.right);
                }
                if(/hidden|clip|auto|scroll/.test(oy)){
                  vis.top=Math.max(vis.top,nr.top);
                  vis.bottom=Math.min(vis.bottom,nr.bottom);
                }
              }
              var cp=(st.clipPath||'').trim();
              if(cp&&cp!=='none'){
                // QC3 minor 5: inset(calc(...)) has nested
                // parens/spaces; parse it instead of rejecting
                // a provably-visible element. Tokenise on
                // top-level spaces only, evaluate calc() sums
                // of px/% terms.
                var m=/^inset\((.*)\)$/.exec(cp);
                if(!m) return false;
                var body=m[1].split(/\s+round\s+/)[0].trim();
                var parts=[],depth=0,cur='';
                for(var ci=0;ci<body.length;ci++){
                  var ch=body.charAt(ci);
                  if(ch==='(') depth++;
                  if(ch===')') depth--;
                  if(depth===0&&/\s/.test(ch)){
                    if(cur){parts.push(cur);cur='';}
                  }else cur+=ch;
                }
                if(cur) parts.push(cur);
                var vals=parts.map(function(v,i){
                  var base=(i%2===0)?nr.height:nr.width;
                  var inner=v;
                  if(/^calc\(/i.test(v)){
                    inner=v.replace(/^calc\(/i,'')
                      .replace(/\)$/,'');
                  }
                  var total=0;
                  var terms=inner.match(/[+-]?[^+-]+/g)||[];
                  for(var ti=0;ti<terms.length;ti++){
                    var term=terms[ti].replace(/\s+/g,'');
                    var n=parseFloat(term)||0;
                    total+=(term.indexOf('%')>=0)
                      ?n/100*base:n;
                  }
                  return total;
                });
                var ins;
                if(vals.length===1) ins=[vals[0],vals[0],vals[0],vals[0]];
                else if(vals.length===2) ins=[vals[0],vals[1],vals[0],vals[1]];
                else if(vals.length===3) ins=[vals[0],vals[1],vals[2],vals[1]];
                else ins=vals;
                vis.top=Math.max(vis.top,nr.top+ins[0]);
                vis.right=Math.min(vis.right,nr.right-ins[1]);
                vis.bottom=Math.min(vis.bottom,nr.bottom-ins[2]);
                vis.left=Math.max(vis.left,nr.left+ins[3]);
              }
            }
            node=node.parentElement;depth++;
          }
          if(r.width<=0||r.height<=0) return false;
          return (vis.right-vis.left)>=r.width*0.5&&
            (vis.bottom-vis.top)>=r.height*0.5;
        }
        function isUsable(el){
          if(!el||isSearchLike(el)||!isEditable(el)) return false;
          if(el.disabled) return false;
          if(el.getAttribute&&el.getAttribute('aria-disabled')==='true') return false;
          if(el.closest&&el.closest('[aria-hidden="true"]')) return false;
          var r=el.getBoundingClientRect();
          if(r.width<40||r.height<12) return false;
          var vw=window.innerWidth||0,vh=window.innerHeight||0;
          if(vw>0&&(r.right<=0||r.left>=vw)) return false;
          if(vh>0&&(r.bottom<=0||r.top>=vh)) return false;
          if(!isVisibleChain(el)) return false;
          return true;
        }
        function findMuseComposer(){
          var sels=[__SELECTORS__];
          var seen=[];
          var best=null,bestScore=-1;
          for(var i=0;i<sels.length;i++){
            var nodes;
            try{ nodes=document.querySelectorAll(sels[i]); }catch(e){ continue; }
            for(var j=0;j<nodes.length;j++){
              var el=nodes[j];
              if(seen.indexOf(el)>=0) continue;
              seen.push(el);
              if(!isUsable(el)) continue;
              var r=el.getBoundingClientRect();
              var score=(sels.length-i)*1000;
              if(el.closest&&el.closest('[data-hatch-composer-root]')) score+=400;
              score+=Math.min(r.width,600)/10;
              var vh=window.innerHeight||0;
              if(vh>0) score+=(r.top/vh)*200;
              if(score>bestScore){bestScore=score;best=el;}
            }
          }
          return best;
        }
        function museComposerText(el){
          if(!el) return null;
          if(typeof el.value==='string'&&!el.isContentEditable) return el.value;
          return el.innerText||'';
        }
        function findMuseSendButton(ed){
          if(!ed) return null;
          var sels=[__SEND_SELECTORS__];
          var edRect=ed.getBoundingClientRect();
          var best=null,bestScore=-1;
          for(var i=0;i<sels.length;i++){
            var nodes;
            try{ nodes=document.querySelectorAll(sels[i]); }catch(e){ continue; }
            for(var j=0;j<nodes.length;j++){
              var b=nodes[j];
              if(b.disabled||b.getAttribute('aria-disabled')==='true') continue;
              if(b.closest&&b.closest('[aria-hidden="true"]')) continue;
              var r=b.getBoundingClientRect();
              if(r.width===0||r.height===0) continue;
              if(!isVisibleChain(b)) continue;
              // QC3 M-1: a long prompt grows the composer
              // upward while the send button stays aligned to
              // its BOTTOM, so top-alignment alone misses it.
              // Accept vertical overlap with the composer band
              // OR bottom-alignment within 120px; a button far
              // outside the band is still rejected.
              var vOverlap=r.top<edRect.bottom&&r.bottom>edRect.top;
              var bottomDiff=Math.abs(r.bottom-edRect.bottom);
              if(!vOverlap&&bottomDiff>120) continue;
              if(r.left>edRect.right+80||r.right<edRect.left-80) continue;
              var vDist=vOverlap?0:Math.min(
                Math.abs(r.top-edRect.top),bottomDiff);
              var dist=vDist+Math.abs(r.left-edRect.right);
              var score=(sels.length-i)*100000-dist;
              if(score>bestScore){bestScore=score;best=b;}
            }
          }
          return best;
        }
        function normalizeComposerText(t){
          return String(t||'').replace(/[\u200b\ufeff]/g,'')
            .replace(/[\u2018\u2019]/g,"'")
            .replace(/[\u201c\u201d]/g,'"')
            .replace(/\u2014/g,'--').replace(/\u2013/g,'-')
            .replace(/\s+/g,' ').trim();
        }
        function stripMarkdownMarkers(t){
          // Editors that render markdown drop/convert markers
          // (**bold**, `code`, # headings, > quotes, bullets);
          // comparing marker-stripped text keeps that from
          // false-failing a complete insert.
          return t.replace(/[*_`#>\u2022\u00b7]/g,'')
            .replace(/\s+/g,' ').trim();
        }
        function insertVerified(el,prompt){
          // Full-insert proof before any click. Primary: full
          // normalized equality (or markdown-marker-stripped
          // equality). Fallback for trivial editor decoration
          // is tight (QC tahap 3 minor 4): near-equal length
          // (<=0.5%), exact prefix+suffix, AND exact interior
          // windows at 25/50/75% in order — a same-length
          // garbled middle no longer passes on prefix+suffix
          // alone. A truncated long template fails here
          // instead of sending half.
          var got=normalizeComposerText(museComposerText(el));
          var want=normalizeComposerText(prompt);
          if(!want) return false;
          if(got===want) return true;
          if(stripMarkdownMarkers(got)===stripMarkdownMarkers(want)){
            return true;
          }
          var lenOk=Math.abs(got.length-want.length)<=
            Math.max(4,Math.floor(want.length*0.005));
          if(!lenOk) return false;
          var pre=want.slice(0,60),suf=want.slice(-60);
          if(got.indexOf(pre)!==0) return false;
          if(got.slice(-suf.length)!==suf) return false;
          var from=pre.length;
          var fracs=[0.25,0.5,0.75];
          for(var i=0;i<fracs.length;i++){
            var start=Math.max(from,
              Math.floor(want.length*fracs[i])-20);
            var win=want.slice(start,start+40);
            if(win.length<20) continue;
            var at=got.indexOf(win,from);
            if(at<0) return false;
            from=at+win.length;
          }
          return true;
        }
        function clearFailedInsert(el){
          // QC tahap 3 minor 3: the composer was verified
          // EMPTY before this insert in the same JS run, so
          // anything in it now is only our partial text.
          // Remove just that, so a failed insert does not
          // leave a draft that blocks the next attempt with
          // COMPOSER_NOT_EMPTY. Best effort: callers still
          // tell Ambri text may remain and to delete manually.
          try{
            if(typeof el.value==='string'&&!el.isContentEditable){
              el.value='';
            }else{
              var sel=window.getSelection&&window.getSelection();
              if(sel&&document.createRange){
                var range=document.createRange();
                range.selectNodeContents(el);
                sel.removeAllRanges();
                sel.addRange(range);
                var deleted=false;
                try{
                  deleted=document.execCommand('delete',false,null);
                }catch(e2){ deleted=false; }
                sel.removeAllRanges();
                // QC3 minor 5: composer was verified empty
                // before our insert, so any text left after a
                // failed/partial delete is ours — clear it
                // directly rather than leaving a blocking draft.
                if((!deleted||(el.textContent||'').trim())&&
                    el.textContent!==undefined){
                  el.textContent='';
                }
              }else if(el.textContent!==undefined){
                el.textContent='';
              }
            }
            el.dispatchEvent(new Event('input',{bubbles:true}));
            el.dispatchEvent(new Event('change',{bubbles:true}));
          }catch(e){}
        }
    """.trimIndent()

    private val READY_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return false;
          __FINDER__
          return !!findMuseComposer();
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val TEXT_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return null;
          __FINDER__
          var ed=findMuseComposer();
          if(!ed) return null;
          return museComposerText(ed);
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val SEND_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return 'NO_INPUT';
          __FINDER__
          var ed=findMuseComposer();
          if(!ed) return 'NO_INPUT';
          if((museComposerText(ed)||'').trim()) return 'COMPOSER_NOT_EMPTY';
          ed.focus();
          var inserted=false;
          var isLexical=ed.getAttribute&&
            ed.getAttribute('data-lexical-editor')==='true';
          if(isLexical||ed.isContentEditable){
            try{ inserted=document.execCommand('insertText',false,__PROMPT_JSON__); }
            catch(e){ inserted=false; }
          }else{
            try{
              var setter=Object.getOwnPropertyDescriptor(
                window.HTMLTextAreaElement.prototype,'value').set;
              setter.call(ed,__PROMPT_JSON__);
              inserted=true;
            }catch(e){ try{ ed.value=__PROMPT_JSON__; inserted=true; }catch(e2){} }
          }
          ed.dispatchEvent(new Event('input',{bubbles:true}));
          ed.dispatchEvent(new Event('change',{bubbles:true}));
          if(!inserted||!insertVerified(ed,__PROMPT_JSON__)){
            clearFailedInsert(ed);
            return 'INSERT_FAILED';
          }
          var btn=findMuseSendButton(ed);
          if(btn){ btn.click(); return 'TYPED_CLICK_SCHEDULED'; }
          ed.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
          ed.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
          return 'TYPED_NO_BUTTON';
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val CLICK_SEND_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return 'NO_BUTTON';
          __FINDER__
          var ed=findMuseComposer();
          var btn=findMuseSendButton(ed);
          if(!btn) return 'NO_BUTTON';
          btn.click();
          return 'CLICKED';
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    // QC1-3: canonical extraction, same as the door-knock
    // snapshot hash path, so reply text and reply hash can
    // never disagree attached vs detached.
    private val REPLY_TEMPLATE = """
        (function(){
          __CANONICAL__
          if(!__HOST_GUARD__) return '';
          var nodes=document.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i], [data-message-item][data-message-role="assistant"]');
          if(!nodes.length) return '';
          return dkCanonicalText(nodes[nodes.length-1]);
        })()
    """.trimIndent()
        .replace("__CANONICAL__", DoorKnockJs.canonicalTextJs())
        .replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val DIAGNOSTICS_TEMPLATE = """
        (function(){
          __FINDER__
          var ed=null;
          try{ ed=findMuseComposer(); }catch(e){ ed=null; }
          return JSON.stringify({
            host:location.hostname||'',
            path:location.pathname||'',
            readyState:document.readyState||'',
            visibility:document.visibilityState||'',
            composerFound:!!ed,
            composerTag:ed?String(ed.tagName||'').toLowerCase():'',
            innerWidth:window.innerWidth||0,
            innerHeight:window.innerHeight||0
          });
        })()
    """.trimIndent()
}
