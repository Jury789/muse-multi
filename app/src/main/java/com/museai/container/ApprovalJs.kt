package com.museai.container

import org.json.JSONObject

/**
 * 1.3.6-bos — DOM detection + click for Muse approval /
 * permission cards, mirrored onto the home panel so Ambri can
 * decide without opening the worker profile.
 *
 * UNVERIFIED-LIVE: the exact muse.ai approval-card DOM has not
 * been inspected on Ambri's phone. Detection is therefore
 * text-based (Indonesian/English button labels, mirroring
 * ApprovalLogic.classifyButtonLabel) plus a nearest-common-card
 * climb, and every click re-detects and refuses when the card
 * fingerprint changed. Nothing here ever clicks without an
 * explicit home-panel tap from Ambri.
 */
object ApprovalJs {

    // Shared finder. Returns null or
    // {card, body, title, site, labels:{ONCE,ALWAYS,DENY},
    //  buttons:{ONCE:el,...}, fingerprint}.
    private val FINDER_JS = """
        function __norm(s){return (s||'').trim().replace(/^[^a-zA-Z0-9]+/,'').toLowerCase().replace(/\s+/g,' ').trim().replace(/[.!:;]+${'$'}/,'');}
        function __classify(raw){
          var label=__norm(raw);
          if(!label||label.length>60)return null;
          if(label.indexOf('selalu izinkan')>=0||label.indexOf('always allow')>=0||
             label.indexOf('selalu setujui')>=0||label.indexOf('always approve')>=0||
             label.indexOf('izinkan selalu')>=0)return 'ALWAYS';
          if(label==='tolak'||label==='deny'||label==='reject'||
             label.indexOf('tolak ')===0||label.indexOf('deny ')===0||
             label.indexOf('reject ')===0||
             label.indexOf('jangan izinkan')>=0||label.indexOf('tidak izinkan')>=0||
             label.indexOf('do not allow')>=0||label.indexOf("don't allow")>=0||
             label==='batal'||label==='cancel'||label==='batalkan'||label.indexOf('batalkan ')===0)return 'DENY';
          if(label.indexOf('izinkan sekali')>=0||label.indexOf('allow once')>=0||
             label.indexOf('izinkan kali ini')>=0||label.indexOf('allow this time')>=0||
             label==='izinkan'||label==='allow'||label.indexOf('izinkan akses')===0||
             label.indexOf('allow access')===0||label==='setujui'||label==='approve'||
             label.indexOf('approve access')===0||
             label==='bagikan'||label==='share'||label==='verifikasi'||label==='verify'||
             label==='ya, izinkan'||label==='yes, allow')return 'ONCE';
          return null;
        }
        function __visible(el){
          if(!el||el.disabled)return false;
          if(el.getAttribute&&el.getAttribute('aria-disabled')==='true')return false;
          var r=el.getBoundingClientRect();
          var pageW=document.documentElement?
            document.documentElement.getBoundingClientRect().width:0;
          if(pageW>0&&(!r||r.width<=0||r.height<=0))return false;
          var st=window.getComputedStyle(el);
          if(!st||st.display==='none'||st.visibility==='hidden')return false;
          if(parseFloat(st.opacity||'1')<=0)return false;
          return true;
        }
        function __label(el){
          return ((el.innerText||el.value||el.getAttribute('aria-label')||'')+'').trim();
        }
        function __fingerprint(text){
          var n=(text||'').toLowerCase().replace(/\s+/g,' ').trim();
          var h=5381;
          for(var i=0;i<n.length;i++){h=(((h<<5)+h)+n.charCodeAt(i))>>>0;}
          return h.toString(16);
        }
        function __site(text){
          var lower=(text||'').toLowerCase();
          function external(d){
            return d!=='muse.ai'&&d.slice(-8)!=='.muse.ai'&&
              d!=='gemini.google.com'&&d.slice(-18)!=='.gemini.google.com';
          }
          var sent=lower.match(/(?:membagikan informasi kepada|share information with|sharing information with|membagikan kepada|share with)\s+((?:[a-z0-9-]+\.)+(?:com|net|org|io|ai|dev|app|co|id|me|site|online|xyz))/);
          if(sent)return external(sent[1])?sent[1]:'';
          var m=lower.match(/\b(?:[a-z0-9-]+\.)+(?:com|net|org|io|ai|dev|app|co|id|me|site|online|xyz)\b/g)||[];
          var seen={};var domains=[];
          for(var i=0;i<m.length;i++){
            if(external(m[i])&&!seen[m[i]]){seen[m[i]]=true;domains.push(m[i]);}
          }
          return domains.length===1?domains[0]:'';
        }
        function __findApproval(){
          var host=(location.hostname||'').toLowerCase();
          var okHost=host==='muse.ai'||host.slice(-8)==='.muse.ai'||
            host==='gemini.google.com'||host.slice(-18)==='.gemini.google.com';
          if(!okHost)return null;
          var nodes=document.querySelectorAll('button,[role="button"],input[type="button"],input[type="submit"]');
          var candidates=[];
          for(var i=0;i<nodes.length;i++){
            var el=nodes[i];
            if(!__visible(el))continue;
            var action=__classify(__label(el));
            if(action)candidates.push({el:el,action:action,label:__label(el)});
          }
          if(candidates.length<2)return null;
          var keywords=['membagikan informasi kepada',
            'share information with','sharing information with',
            'meminta izin','permission to','izin untuk mengakses',
            'allow access to'];
          var best=null;
          for(var c=0;c<candidates.length;c++){
            var node=candidates[c].el;
            for(var depth=0;depth<8&&node&&node!==document.body;depth++){
              node=node.parentElement;
              if(!node)break;
              var inside=[];
              var seen={};
              for(var k=0;k<candidates.length;k++){
                if(node.contains(candidates[k].el)&&!seen[candidates[k].action]){
                  seen[candidates[k].action]=true;
                  inside.push(candidates[k]);
                }
              }
              var hasDeny=!!seen['DENY'];
              var hasAllow=!!seen['ONCE']||!!seen['ALWAYS'];
              if(!hasDeny||!hasAllow)continue;
              var body=((node.innerText||'')+'').trim();
              if(body.length<20||body.length>4000)continue;
              var lower=body.toLowerCase();
              var keyword=false;
              for(var w=0;w<keywords.length;w++){
                if(lower.indexOf(keywords[w])>=0){keyword=true;break;}
              }
              var site=__site(body);
              var bound=keyword||
                (lower.indexOf('izinkan')>=0&&
                 lower.indexOf('membagikan')>=0)||
                (!!seen['ALWAYS']&&
                 (lower.indexOf('izin')>=0||
                  lower.indexOf('allow')>=0));
              if(!bound)continue;
              var explicitGrant=false;
              for(var g=0;g<inside.length;g++){
                var gl=__norm(inside[g].label);
                if((inside[g].action==='ONCE'||
                    inside[g].action==='ALWAYS')&&
                   gl.indexOf('bagikan')!==0&&
                   gl.indexOf('verifikasi')!==0&&
                   gl.indexOf('share')!==0&&
                   gl.indexOf('verify')!==0){
                  explicitGrant=true;
                }
              }
              if(!explicitGrant&&!seen['ALWAYS'])continue;
              if(!best||body.length<best.body.length){
                var labels={};var buttons={};
                for(var b=0;b<inside.length;b++){
                  labels[inside[b].action]=inside[b].label;
                  buttons[inside[b].action]=inside[b].el;
                }
                var lines=body.split('\n');
                var title='';
                for(var t=0;t<lines.length;t++){
                  if(lines[t].trim()){title=lines[t].trim();break;}
                }
                best={card:node,body:body,title:title.slice(0,200),
                  site:site,labels:labels,buttons:buttons,
                  fingerprint:__fingerprint(body)};
              }
              break;
            }
          }
          return best;
        }
    """.trimIndent()

    /** JSON string: {found:false} or the full card. */
    fun detectJs(): String = """
        (function(){
        $FINDER_JS
        var found=__findApproval();
        if(!found)return JSON.stringify({found:false});
        return JSON.stringify({found:true,title:found.title,
          body:found.body.slice(0,4000),site:found.site,
          labels:found.labels,fingerprint:found.fingerprint});
        })()
    """.trimIndent()

    /**
     * Click one approval button, but only on the exact card
     * Ambri saw on the home panel. Returns CLICKED, NONE (card
     * gone), CHANGED (different card now), NO_BUTTON (action not
     * offered on this card), or NOT_VISIBLE.
     */
    fun clickJs(action: ApprovalAction, expectedFingerprint: String): String {
        val actionJson = JSONObject.quote(action.name)
        val fingerprintJson = JSONObject.quote(expectedFingerprint)
        return """
            (function(){
            $FINDER_JS
            var found=__findApproval();
            if(!found)return 'NONE';
            if(found.fingerprint!==$fingerprintJson)return 'CHANGED';
            var btn=found.buttons[$actionJson];
            if(!btn)return 'NO_BUTTON';
            if(!__visible(btn))return 'NOT_VISIBLE';
            btn.click();
            return 'CLICKED';
            })()
        """.trimIndent()
    }
}
