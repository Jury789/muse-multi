package com.museai.container

/**
 * 1.3.5-bos — Gemini composer finding, shared by ready / read /
 * send / click-send / diagnostics so the five paths can never
 * disagree about what "the composer" is.
 *
 * Live context (2026-12-13, 1.3.4-bos): Template Motion Graphic
 * from home failed after ~16s with "Kotak chat Gemini belum
 * siap" while the visible Gemini chat showed an empty composer.
 * The primary cause was native (JS queued on a detached
 * WebView, see MuseWebViewManager.runOnMain), but the selector
 * set was also English-only and had no rich-textarea anchor, so
 * an Indonesian Gemini UI ("Masukkan perintah untuk Gemini")
 * could miss even when attached. This finder covers ID + EN
 * labels, the rich-textarea / ql-editor structure Gemini
 * actually renders, contenteditable textboxes and plain
 * textareas — while rejecting hidden elements and search boxes.
 *
 * Pure Kotlin string building (no Android) so unit tests can
 * pin the selector set offline. Still UNVERIFIED-LIVE against
 * the current Gemini DOM; diagnostics report what was found.
 */
object GeminiComposerJs {

    /**
     * Candidate selectors, most specific first. Scoring in the
     * finder also rewards prompt-ish aria-labels, width and a
     * position near the bottom of the viewport (the composer
     * lives there; a search box lives at the top).
     */
    val SELECTORS: List<String> = listOf(
        "rich-textarea .ql-editor[contenteditable=\"true\"]",
        "rich-textarea [contenteditable=\"true\"][role=\"textbox\"]",
        "rich-textarea [contenteditable=\"true\"]",
        "[aria-label=\"Enter a prompt for Gemini\"]",
        "[aria-label=\"Masukkan perintah untuk Gemini\"]",
        "[aria-label*=\"prompt for Gemini\" i]",
        "[aria-label*=\"perintah untuk Gemini\" i]",
        "div.ql-editor[contenteditable=\"true\"][role=\"textbox\"]",
        "div.ql-editor[contenteditable=\"true\"]",
        ".ql-editor[contenteditable=\"true\"]",
        "[contenteditable=\"true\"][role=\"textbox\"][aria-label*=\"prompt\" i]",
        "[contenteditable=\"true\"][role=\"textbox\"][aria-label*=\"perintah\" i]",
        "[contenteditable=\"true\"][role=\"textbox\"]",
        "textarea[aria-label*=\"prompt\" i]",
        "textarea[aria-label*=\"perintah\" i]",
        "textarea[placeholder*=\"Gemini\" i]",
        "textarea[placeholder*=\"perintah\" i]",
        "textarea[placeholder*=\"prompt\" i]"
    )

    /** Send-button labels, ID + EN, exact before substring. */
    val SEND_BUTTON_SELECTORS: List<String> = listOf(
        "button[aria-label=\"Send message\"]",
        "button[aria-label=\"Kirim pesan\"]",
        "button[aria-label=\"Send\"]",
        "button[aria-label=\"Kirim\"]",
        "button.send-button",
        "button[data-testid*=\"send\" i]",
        "button[aria-label*=\"send message\" i]",
        "button[aria-label*=\"kirim pesan\" i]"
    )

    private fun jsStringList(values: List<String>): String =
        values.joinToString(",") { "'" + it.replace("\\", "\\\\").replace("'", "\\'") + "'" }

    /**
     * JS function declaration `findGeminiComposer()` returning
     * the best visible composer element or null. Rejects:
     * zero-size / display:none / visibility:hidden / opacity:0,
     * aria-hidden ancestors, disabled / aria-disabled, and
     * search-like fields (type=search or search/cari/telusuri
     * in aria-label, placeholder, name or id).
     */
    fun finderJs(): String = FINDER_TEMPLATE
        .replace("__SELECTORS__", jsStringList(SELECTORS))
        .replace("__SEND_SELECTORS__", jsStringList(SEND_BUTTON_SELECTORS))

    private fun withFinder(template: String): String =
        template.replace("__FINDER__", finderJs())

    fun readyJs(): String = withFinder(READY_TEMPLATE)

    fun textJs(): String = withFinder(TEXT_TEMPLATE)

    /** [promptJson] is an already JSON-quoted string literal. */
    // QC3 minor 1: finder already substituted send selectors;
    // a second replace AFTER the prompt would mutate a prompt
    // literally containing __SEND_SELECTORS__.
    fun sendJs(promptJson: String): String = withFinder(SEND_TEMPLATE)
        .replace("__PROMPT_JSON__", promptJson)

    fun clickSendJs(): String = withFinder(CLICK_SEND_TEMPLATE)
        .replace("__SEND_SELECTORS__", jsStringList(SEND_BUTTON_SELECTORS))

    /**
     * Safe diagnostics only: host, path (no query), readyState,
     * visibility, whether a composer was found, viewport size.
     * Never any page text.
     */
    fun diagnosticsJs(): String = withFinder(DIAGNOSTICS_TEMPLATE)

    // Hostname guard shared shape: exact Gemini host or a
    // subdomain of it. The old exact-only guard is kept strict
    // enough to never type into a login/other page, while not
    // failing if Gemini serves from a subdomain.
    private const val HOST_GUARD_JS =
        "(location.hostname==='gemini.google.com'||" +
            "location.hostname.slice(-18)==='.gemini.google.com')"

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
          // Aria-label candidates must actually accept text:
          // a labelled read-only banner is not a composer.
          if(el.readOnly) return false;
          if(el.getAttribute&&el.getAttribute('aria-readonly')==='true') return false;
          if(el.isContentEditable) return true;
          var tag=(el.tagName||'').toUpperCase();
          if(tag==='TEXTAREA') return true;
          if(tag==='INPUT'){
            var t=((el.getAttribute&&el.getAttribute('type'))||'text').toLowerCase();
            return t==='text'||t===''||t==='search';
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
        function findGeminiComposer(){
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
              var label=((el.getAttribute&&el.getAttribute('aria-label'))||'');
              var score=(sels.length-i)*1000;
              if(/prompt|perintah/i.test(label)) score+=500;
              if(el.closest&&el.closest('rich-textarea')) score+=400;
              score+=Math.min(r.width,600)/10;
              // Composer sits near the bottom; search at the top.
              var vh=window.innerHeight||0;
              if(vh>0) score+=(r.top/vh)*200;
              if(score>bestScore){bestScore=score;best=el;}
            }
          }
          return best;
        }
        function geminiComposerText(el){
          if(!el) return null;
          if(typeof el.value==='string') return el.value;
          return el.innerText||'';
        }
        function findGeminiSendButton(ed){
          // No composer, no click: guessing a send button from
          // the page corner could tap an unrelated control.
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
              // Must sit beside the composer (same band,
              // horizontally overlapping/adjacent), not a stray
              // send-labelled button elsewhere on the page.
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
          var got=normalizeComposerText(geminiComposerText(el));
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
          return !!findGeminiComposer();
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val TEXT_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return null;
          __FINDER__
          var ed=findGeminiComposer();
          if(!ed) return null;
          return geminiComposerText(ed);
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val SEND_TEMPLATE = """
        (function(){
          if(!__HOST_GUARD__) return 'NO_INPUT';
          __FINDER__
          var ed=findGeminiComposer();
          if(!ed) return 'NO_INPUT';
          if((geminiComposerText(ed)||'').trim()) return 'COMPOSER_NOT_EMPTY';
          ed.focus();
          var inserted=false;
          if(typeof ed.value==='string'&&!ed.isContentEditable){
            try{
              var proto=ed.tagName==='TEXTAREA'
                ?window.HTMLTextAreaElement.prototype
                :window.HTMLInputElement.prototype;
              var setter=Object.getOwnPropertyDescriptor(proto,'value').set;
              setter.call(ed,__PROMPT_JSON__);
              inserted=true;
            }catch(e){ try{ ed.value=__PROMPT_JSON__; inserted=true; }catch(e2){} }
          }else{
            try{ inserted=document.execCommand('insertText',false,__PROMPT_JSON__); }
            catch(e){ inserted=false; }
            if(!inserted){
              try{
                var ev=new InputEvent('beforeinput',{
                  bubbles:true,cancelable:true,
                  inputType:'insertText',data:__PROMPT_JSON__
                });
                ed.dispatchEvent(ev);
                inserted=(geminiComposerText(ed)||'').trim().length>0;
              }catch(e){ inserted=false; }
            }
          }
          ed.dispatchEvent(new Event('input',{bubbles:true}));
          ed.dispatchEvent(new Event('change',{bubbles:true}));
          if(!inserted||!insertVerified(ed,__PROMPT_JSON__)){
            clearFailedInsert(ed);
            return 'INSERT_FAILED';
          }
          var btn=findGeminiSendButton(ed);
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
          var ed=findGeminiComposer();
          var btn=findGeminiSendButton(ed);
          if(!btn) return 'NO_BUTTON';
          btn.click();
          return 'CLICKED';
        })()
    """.trimIndent().replace("__HOST_GUARD__", HOST_GUARD_JS)

    private val DIAGNOSTICS_TEMPLATE = """
        (function(){
          __FINDER__
          var ed=null;
          try{ ed=findGeminiComposer(); }catch(e){ ed=null; }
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
