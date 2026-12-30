package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

import com.sun.net.httpserver.HttpExchange;

/**
 * The field records' pages (2026-11-27), served by FieldPacketListener and shown in the Teleonome's Home page pills:
 *   GET /fieldrecords/                       areas, Arrivals, plants and beds in no area, "+ Area"
 *   GET /fieldrecords/area/<area>/           one area: its plants and beds; rename / delete the area
 *   GET /fieldrecords/area/<area>/calendar[?m=yyyy-MM]   the area's month (2026-12-18): irrigation and fertilizing done,
 *                                            and to do (its care settings, hot days in the forecast)
 *   GET /fieldrecords/today/                 what is to be done today in every area (2026-12-19, the Home page's "Today"
 *                                            pill, second after Map): the calendar's rules, plant by plant
 *   GET /fieldrecords/arrivals/              visits waiting to be filed, each with a File form
 *   GET /fieldrecords/arrivals/<id>/<photo>
 *   GET /fieldrecords/settings/              the areas' settings (2026-12-18): irrigate / fertilize every N days, which
 *                                            colour each area's pill on the Home page (the pill row's cog)
 *   GET /fieldrecords/new-area               just the "+ Area" form (the pill of that name)
 *   GET /fieldrecords/subjects.json          {"Areas": [..], "Subjects": [{"Record Id","Name","Type","Area","Visits","Last Visit",
 *                                            "Size","Recommendation"?,"Last Irrigated"?,"Last Fertilized"?}], "Inputs": [..], "Arrivals"}
 *                                            - Paula's "For" list and Care Round
 *   GET /fieldrecords/<record id>/           one plant or bed: readings over time, its visits, photos, analyses; Move
 *   GET /fieldrecords/<record id>/<file>     a photo, or record.json
 *   GET /fieldrecords/inputs/                fertilizers and the like (FieldInputs, 2026-12-03); "+ Add input" from a photo
 *   GET /fieldrecords/inputs/<input id>/     one input: its photos, what Claude read, the form to check and save it
 * Reading is open on the local network, like the Teleonome's pages. Every change is an action (FieldRecordActions)
 * posted to /fieldaction with the 6-digit code, carried out at the next Async Cycle - the pages show it as waiting,
 * then reload.
 */
public class FieldRecordPages {

	private static final String[][] VALUES = {
		{"moist", "Moisture %", "1"}, {"temp", "Soil &deg;C", "1"}, {"ph", "pH", "1"}, {"ec", "EC uS/cm", "0"},
		{"n", "N*", "0"}, {"p", "P*", "0"}, {"k", "K*", "0"}, {"salt", "Salt", "0"}};

	private static final String STYLE = "<meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
			+ "<style>:root{--bg:#fff;--fg:#212529;--muted:#6c757d;--line:#dee2e6;--card:#f8f9fa;--link:#2a670e;--warn:#b45309}"
			+ "@media(prefers-color-scheme:dark){:root{--bg:#1b1d1f;--fg:#e9ecef;--muted:#adb5bd;--line:#3a3f44;--card:#24272a;--link:#8fd16a;--warn:#f59f00}}"
			+ "body{font-family:system-ui,sans-serif;margin:0 auto;max-width:900px;padding:16px;background:var(--bg);color:var(--fg)}"
			+ "a{color:var(--link)}h1{font-size:22px;margin:4px 0 10px}h2{font-size:18px;margin:0 0 6px}.m{color:var(--muted);font-size:13px}"
			+ ".card{border:1px solid var(--line);border-radius:10px;padding:12px;margin:12px 0;background:var(--card)}"
			+ ".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:10px}.grid .card{margin:0}"
			+ "table{border-collapse:collapse;font-size:14px;margin:6px 0;width:100%;overflow-x:auto;display:block}"
			+ "td,th{border:1px solid var(--line);padding:4px 6px;text-align:right;white-space:nowrap}th:first-child,td:first-child{text-align:left}"
			+ ".ph{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0}.ph img{width:140px;height:140px;object-fit:cover;border-radius:8px}"
			+ ".note{white-space:pre-wrap}.an{white-space:pre-wrap;border-left:3px solid var(--link);padding:6px 10px;margin:8px 0;background:var(--bg)}"
			+ "form{display:flex;flex-wrap:wrap;gap:6px;align-items:center;margin:8px 0}input,select,button{font:inherit;padding:6px 8px;border-radius:6px;border:1px solid var(--line);background:var(--bg);color:var(--fg)}"
			+ "button{background:var(--link);color:#fff;border:0;cursor:pointer}button.sec{background:transparent;color:var(--fg);border:1px solid var(--line)}"
			+ ".badge{display:inline-block;min-width:20px;padding:1px 7px;border-radius:10px;background:var(--warn);color:#fff;font-size:13px;text-align:center}"
			+ ".msg{font-size:13px;color:var(--warn)}.msg:empty{display:none}nav{font-size:14px;margin-bottom:6px}"
			+ ".fi{display:grid;grid-template-columns:auto minmax(0,1fr);gap:6px 10px;align-items:start;margin:8px 0}.fi label{color:var(--muted);font-size:13px;padding-top:7px}"
			+ ".fi input,.fi select,.fi textarea{width:100%;box-sizing:border-box}textarea{font:inherit;padding:6px 8px;border-radius:6px;border:1px solid var(--line);background:var(--bg);color:var(--fg)}"
			+ ".tag{display:inline-block;padding:1px 7px;border-radius:10px;font-size:12px;font-weight:600;color:#fff;background:var(--muted)}.tag.ok{background:var(--link)}.tag.wait{background:var(--warn)}"
			+ ".thumb{width:64px;height:64px;object-fit:cover;border-radius:6px;float:right;margin-left:8px}"
			+ ".tb{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;margin:4px 0 10px}.tb h1{margin:0}"
			+ ".tbb{display:flex;gap:6px}.tbb a{text-decoration:none;font-size:14px;font-weight:600;padding:6px 12px;border-radius:999px;border:1px solid var(--line);color:var(--fg);background:var(--card)}"
			+ ".tbb a.on{background:var(--link);border-color:var(--link);color:#fff}"
			// the care buttons (2026-12-18, Ari: they looked like the "Last irrigation" labels above them): square-ish, solid,
			// an icon each, raised - the labels stay pale round pills
			+ ".cb{display:flex;flex-wrap:wrap;gap:8px;margin:10px 0}.cbad{display:inline-flex;align-items:center;gap:6px;font-size:14px;font-weight:600;padding:8px 12px;border-radius:6px;border:0;cursor:pointer;"
			+ "color:#fff;background:#7a4f24;box-shadow:0 1px 2px rgba(0,0,0,.3),inset 0 -2px 0 rgba(0,0,0,.18)}.cbad:hover{filter:brightness(1.1)}.cbad:active{transform:translateY(1px);box-shadow:inset 0 1px 2px rgba(0,0,0,.3)}"
			+ ".cbad svg{width:17px;height:17px;flex:0 0 auto}.cbad.irr{background:#1971c2}.cbad.rec{background:var(--link)}.cbad.cam{background:#495057}"
			+ "dialog{border:1px solid var(--line);border-radius:10px;background:var(--bg);color:var(--fg);width:min(520px,92vw);box-sizing:border-box;overflow-x:hidden}div.fer{min-width:0}@media(max-width:560px){dialog .fi{grid-template-columns:minmax(0,1fr);gap:2px}dialog .fi label{padding-top:6px}}dialog::backdrop{background:rgba(0,0,0,.4)}"
			+ ".row{display:flex;gap:6px;margin-bottom:6px}.fi .row .in{flex:1 1 auto;width:auto;min-width:0}.fi .row .amt,.fi .row .un{flex:0 0 72px;width:72px}"
			+ "#frQ{position:fixed;right:10px;bottom:10px;max-width:min(440px,92vw);max-height:45vh;overflow:auto;background:var(--card);border:1px solid var(--line);border-radius:10px;padding:8px 10px;font-size:13px;box-shadow:0 2px 12px rgba(0,0,0,.25);z-index:50}"
			+ "#frQ .it{margin:4px 0}#frQ button{font-size:12px;padding:3px 8px}#frQ .bad{color:#dc3545}.queued{opacity:.45;pointer-events:none}"
			+ ".lirr{display:inline-block;padding:3px 10px;border-radius:99px;background:#e3eefb;color:#1d4f8a;font-size:14px;font-weight:600;margin:0 4px 4px 0}.lirr.fed{background:#efe6da;color:#6b4a2b}"
			+ ".pen{font-size:20px;text-decoration:none;margin-left:6px;color:var(--muted)}.pen:hover{color:var(--link)}label.ed{display:inline-block;width:46px}"
			// a photo opens over the page, not in place of it (2026-12-05, Ari: in the Home page's pill there was no way back)
			+ "#frLb{position:fixed;inset:0;background:rgba(0,0,0,.88);display:flex;align-items:center;justify-content:center;z-index:100;cursor:zoom-out}"
			+ "#frLb img{max-width:96vw;max-height:90vh;object-fit:contain;border-radius:6px}#frLb .x{position:absolute;top:8px;right:16px;color:#fff;font-size:36px;line-height:1}"
			+ ".chm{margin:8px 0;padding:8px 10px;border-radius:10px;white-space:pre-wrap;max-width:92%}.chm.u{background:var(--link);color:#fff;margin-left:auto;width:fit-content}"
			+ ".chm.a{background:var(--bg);border:1px solid var(--line)}.chm.f{opacity:.6}#frChatBox textarea{width:100%;box-sizing:border-box}"
			// an area's care colour (2026-12-18, FieldSubjects.areaCare)
			+ ".st{display:inline-block;padding:2px 9px;border-radius:99px;font-size:13px;font-weight:600;color:#fff;margin:0 4px 4px 0}.st.green{background:#2f9e44}.st.yellow{background:#f0b400;color:#3b2f00}.st.red{background:#d9480f}.st.none{background:var(--muted)}"
			+ ".acf input[type=number]{width:70px}"
			// the area calendar (2026-12-18): done = solid chips, to do = dashed outlines, late = red
			+ ".calh{display:flex;align-items:center;gap:10px;margin:6px 0 8px}.calh h2{margin:0;min-width:150px;text-align:center}.calh a{text-decoration:none;font-size:20px;padding:2px 10px;border:1px solid var(--line);border-radius:6px}"
			+ ".cal{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:4px}.cal .dn{font-size:12px;color:var(--muted);text-align:center;font-weight:600}"
			+ ".cal .d{min-height:86px;border:1px solid var(--line);border-radius:8px;padding:4px;background:var(--card);display:flex;flex-direction:column;gap:3px;min-width:0}"
			+ ".cal .d.out{opacity:.35}.cal .d.today{border:2px solid var(--link)}.cal .d.past{background:var(--bg)}.cal .n{font-size:12px;font-weight:700}.cal .tmp{font-size:11px;color:var(--muted);float:right;font-weight:400}.cal .tmp.hot{color:#d9480f;font-weight:700}"
			+ ".ch{display:flex;align-items:center;gap:3px;font-size:11px;font-weight:600;line-height:1.2;padding:2px 5px;border-radius:5px;border:2px solid transparent;overflow:hidden;white-space:nowrap;text-overflow:ellipsis}"
			+ ".ch svg{width:12px;height:12px;flex:0 0 auto}.ch.done.irr{background:#1971c2;color:#fff}.ch.done.fer{background:#7a4f24;color:#fff}"
			+ ".ch.rain{background:#d0ebff;color:#0b4f7c}.ch.rain.counts{background:#228be6;color:#fff}.cbad.rain{background:#3b8fc4}.rain-e{font-size:13px;margin:2px 0}"
			+ "@media(prefers-color-scheme:dark){.ch.rain{background:#1c3d57;color:#cfe8ff}}"
			+ ".ch.todo.irr{border:2px dashed #1971c2;color:#1971c2}.ch.todo.fer{border:2px dashed #7a4f24;color:#7a4f24}.ch.todo.late{border-color:#d9480f;color:#d9480f;background:#fbe2d9}"
			+ "@media(prefers-color-scheme:dark){.ch.todo.irr{color:#74b0f0;border-color:#74b0f0}.ch.todo.fer{color:#d9a36b;border-color:#d9a36b}.ch.todo.late{background:transparent}}"
			+ "@media(max-width:600px){.cal .d{min-height:64px;padding:2px}.ch .t{display:none}.ch{justify-content:center;padding:2px}.cal .tmp{float:none;display:block}}"
			+ ".leg{display:flex;flex-wrap:wrap;gap:8px;align-items:center;font-size:12px;margin:6px 0 10px}.leg .ch{display:inline-flex}"
			// the Today page (2026-12-19): a row per task, plant names under it
			+ ".tdt{display:flex;gap:10px;align-items:flex-start;padding:8px 0;border-top:1px solid var(--line)}.tdt:first-of-type{border-top:0}.tdt .ch{flex:0 0 auto;display:inline-flex}"
			+ ".tdt .w{font-size:14px;flex:1}.tdt .tdb{flex:0 0 auto;margin-left:auto}.tdt .w a{margin-right:2px}.tdd{font-size:13px;color:var(--muted);margin-top:6px}.tdt .ch .t{display:inline!important}"
			// the weekly irrigation schedule (2026-12-27)
			+ ".isc{font-size:13px}.isc th,.isc td{text-align:center;vertical-align:top}.isc .on{background:#1971c2;color:#fff;font-weight:600}.isc .now{outline:2px solid var(--link);outline-offset:-2px}.isc small{font-weight:400}"
			+ ".isc button{font:inherit;color:inherit;background:none;border:0;padding:0;width:100%;cursor:pointer;text-decoration:underline dotted;text-underline-offset:3px}.isc .off{color:var(--muted)}.isc .off s{display:block}"
			+ ".isc td:has(button):hover{filter:brightness(1.15)}.cbad.stop{background:#c92a2a}"
			+ "</style>";

	// Every form here: fields + a code -> POST /fieldaction. Since 2026-12-04 nothing waits for the Async Cycle: the action
	// joins a queue kept in localStorage (frQ), shown on every page in a small panel that asks Annabelle what became of each
	// (GET /fieldaction/<id>) and offers a refresh when some are done - so many changes can be sent one after another.
	// An area just queued shows at once in every area list ("being made"); actions are carried out in the order sent.
	// The code box is always empty when a page opens (2026-12-04, Ari: a remembered code was easy to miss, and was
	// refused); a code typed on the page is used for every action there, for 12 minutes (the ESP32 takes them up to 15).
	private static final String SCRIPT = "<script>"
			+ "function frCode(){var all=['frCode5','frCode4','frCode3','frCode2','frCode'].map(function(i){return document.getElementById(i)}).filter(Boolean),typed=all.filter(function(x){return x.value.trim()}),"
			// the open popup's own box first (2026-12-31)
			+ "open=all.filter(function(x){return x.closest('dialog[open]')})[0];var box=open&&open.value.trim()?open:typed[0]||open||document.getElementById('frCode');var v=box?box.value.trim():'';"
			+ "if(!/^\\d{6}$/.test(v)){alert('Type the 6-digit code first - the code box is empty.');var hid=box&&box.closest('[hidden]');if(hid)hid.hidden=false;if(box){box.focus();box.scrollIntoView({block:'center'})}return null;}"
			+ "if(window.frCodeAt&&Date.now()-window.frCodeAt>720000){alert('That code was typed more than 12 minutes ago - Annabelle would refuse it. Type the code showing now.');all.forEach(function(x){x.value=''});if(box)box.focus();return null;}"
			+ "return v;}"
			+ "function frLabel(a){var n=a.Name||'';switch(a.Action){case 'createArea':return 'Make area '+n;case 'renameArea':return 'Rename area '+n+' to '+(a['New Name']||'');case 'deleteArea':return 'Delete area '+n;"
			+ "case 'fileArrival':return n?'File '+n+' as new'+(a.Area?' in '+a.Area:''):'File a visit';case 'createSubjects':return 'Add '+a.Names.join(', ')+' to '+a.Area;case 'fileArrivals':return 'File '+(a.Arrivals||[]).length+' visits';"
			+ "case 'discardArrival':return 'Discard a visit';case 'addCare':case 'careArea':var t=document.getElementById('frCareT');return t?t.textContent:a.Kind;case 'setAnalysis':return 'Analysis settings';case 'setAreaCare':return 'Settings of '+n;case 'addRainfall':return 'Rain '+(a.mm||'')+' mm'+(a.Date?' on '+a.Date:'');case 'deleteRainfall':return 'Delete a rain entry';case 'acceptSchedule':return 'Accept the irrigation schedule';case 'cancelSchedule':return 'Stop using the irrigation schedule';case 'cancelScheduleDay':return 'Cancel irrigation of '+a.Area+', '+a.Day;case 'modifyScheduleDay':return 'Irrigate '+a.Area+' '+a.Litres+' L each on '+a['New Day'];"
			+ "case 'moveSubject':return 'Move to '+(a.Area||'no area');case 'renameSubject':return 'Rename to '+(a.Name||'');case 'setSize':return 'Size '+(a.Size||'');case 'startChat':return 'Start a chat';default:return a.Action;}}"
			+ "function frQ(){try{return JSON.parse(localStorage.getItem('frQueue')||'[]')}catch(e){return []}}"
			+ "function frQSave(q){try{localStorage.setItem('frQueue',JSON.stringify(q))}catch(e){}}"
			+ "function frQAdd(id,label,go,area){var q=frQ();q.push({id:id,label:label,go:go||'',area:area||'',at:Date.now(),state:'Inbox'});frQSave(q);frQDraw();frQPoll();}"
			+ "var frPolling=false;"
			+ "function frQPoll(){if(frPolling)return;frPolling=true;setTimeout(frQTick,4000);}"
			+ "function frQTick(){frPolling=false;var open=frQ().filter(function(x){return x.state==='Inbox'});if(!open.length)return;"
			+ "Promise.all(open.map(function(x){return fetch('/fieldaction/'+x.id).then(function(r){return r.json()}).then(function(s){x.state=s.State||'Inbox';x.result=s.Result||'';x.reason=s.Reason||'';}).catch(function(){})}))"
			+ ".then(function(){var cur=frQ(),goTo=null;cur.forEach(function(c){open.forEach(function(o){if(o.id===c.id&&c.state==='Inbox'){c.state=o.state;c.result=o.result;c.reason=o.reason;if(o.state!=='Inbox')c.doneAt=Date.now();"
			+ "if(c.go==='chat'&&o.state==='Done'&&frChatPage(o.result)){goTo=frChatPage(o.result);c.gone=true;}}})});"
			+ "cur=cur.filter(function(c){return !c.gone});frQSave(cur);frQDraw();if(goTo){location.href=goTo;return;}if(cur.some(function(x){return x.state==='Inbox'}))frQPoll();});}"
			+ "function frQDismiss(id){frQSave(frQ().filter(function(x){return x.id!==id}));frQDraw();return false;}"
			+ "function frQRefresh(){frQSave(frQ().filter(function(x){return x.state!=='Done'}));location.reload();return false;}"
			// the queue panel's times and "clear" (2026-12-14, Ari: no time on an error, and "hide" did not erase anything)
			+ "function frQClear(){frQSave(frQ().filter(function(x){return x.state==='Inbox'}));frQDraw();return false;}"
			+ "function frQTime(ms){if(!ms)return '';var d=new Date(ms),n=new Date(),hm=frPad(d.getHours())+':'+frPad(d.getMinutes());"
			+ "return d.toDateString()===n.toDateString()?hm:d.getDate()+'/'+(d.getMonth()+1)+' '+hm;}"
			+ "function frQHide(){try{sessionStorage.setItem('frQHide',sessionStorage.getItem('frQHide')?'':'1')}catch(e){}frQDraw();return false;}"
			+ "function frEsc(s){return String(s).replace(/[&<>\"]/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;'}[c]})}"
			+ "function frQDraw(){var q=frQ(),p=document.getElementById('frQ');if(!document.body)return;if(!p){p=document.createElement('div');p.id='frQ';document.body.appendChild(p);}"
			+ "if(!q.length){p.style.display='none';frAreas();return;}p.style.display='';var hide=false;try{hide=!!sessionStorage.getItem('frQHide')}catch(e){}"
			+ "var w=q.filter(function(x){return x.state==='Inbox'}).length,d=q.filter(function(x){return x.state==='Done'}).length;"
			+ "var h='<div><b>'+(w?w+' waiting for the Async Cycle':'All done')+'</b>'+(d?' <button onclick=\"return frQRefresh()\">Refresh to see '+d+'</button>':'')+(q.length>w?' <a href=\"#\" onclick=\"return frQClear()\">clear '+(q.length-w)+' finished</a>':'')+' <a href=\"#\" onclick=\"return frQHide()\">'+(hide?'show':'hide')+'</a></div>';"
			+ "if(!hide)q.forEach(function(x){var u=x.state!=='Done'?null:x.go==='input'?frInputPage(x.result):x.go==='chat'?frChatPage(x.result):null;"
			+ "h+='<div class=\"it\">'+(x.state==='Inbox'?'&#8987; ':x.state==='Done'?'&#10003; ':'&#10007; ')+frEsc(x.label)+' <span class=\"m\">sent '+frQTime(x.at)+(x.doneAt?', '+(x.state==='Done'?'done':'answered')+' '+frQTime(x.doneAt):'')+'</span>'"
			+ "+(x.state==='Done'&&x.result?' <span class=\"m\">'+frEsc(x.result)+'</span>':'')+(x.state==='Rejected'?' <span class=\"bad\">not done: '+frEsc(x.reason||'refused')+'</span>':'')"
			+ "+(x.state==='Unknown'?' <span class=\"bad\">Annabelle lost it - send it again</span>':'')+(u?' <a href=\"'+u+'\">open</a>':'')"
			+ "+(x.state!=='Inbox'||Date.now()-(x.at||0)>1200000?' <a href=\"#\" class=\"m\" onclick=\"return frQDismiss(\\''+x.id+'\\')\">&times;</a>':'')+'</div>';});"
			+ "p.innerHTML=h;frAreas();}"
			+ "function frAreas(){var pend=frQ().filter(function(x){return x.area&&(x.state==='Inbox'||x.state==='Done')});"
			+ "document.querySelectorAll('select.frArea').forEach(function(s){[].slice.call(s.options).forEach(function(o){if(o.dataset.pending&&!pend.some(function(x){return x.area===o.value}))o.remove()});"
			+ "pend.forEach(function(x){var o=[].filter.call(s.options,function(o){return o.value===x.area})[0];if(o&&!o.dataset.pending)return;"
			+ "if(!o){o=document.createElement('option');o.value=x.area;o.dataset.pending='1';var nw=s.querySelector('option[value=__new]');s.insertBefore(o,nw||null);}o.textContent=x.area+(x.state==='Inbox'?' (being made)':' (made)');})});}"
			+ "function frAct(action,msgId,go){var code=frCode();if(!code)return false;var m=document.getElementById(msgId);var ev=window.event,f=ev&&ev.target&&ev.target.tagName==='FORM'?ev.target:null;"
			+ "var btns=f?f.querySelectorAll('button'):[];[].forEach.call(btns,function(b){b.disabled=true});if(m)m.textContent='Sending...';"
			+ "fetch('/fieldaction',{method:'POST',headers:{'X-Totp-Code':code,'Content-Type':'application/json'},body:JSON.stringify(action)})"
			+ ".then(function(r){return r.json()}).then(function(j){[].forEach.call(btns,function(b){b.disabled=false});if(j.Status!=='Received'){if(m)m.textContent='Not sent: '+(j.Reason||j.Status);return;}"
			+ "var area=action.Action==='createArea'?action.Name.trim():(action.Action==='fileArrivals'&&action['Create Area']?action.Area:'');"
			+ "frQAdd(j['Action Id'],frLabel(action),go===frInputPage?'input':'',area);"
			+ "if(m)m.textContent='Queued - Annabelle does it at the next Async Cycle. You can carry on.';"
			+ "var ids=action['Arrival Id']?[action['Arrival Id']]:(action.Arrivals||[]).map(function(x){return x['Arrival Id']});"
			+ "ids.forEach(function(i){var c=document.querySelector('[data-arrival=\"'+i+'\"]');if(c){c.classList.add('queued');var t=c.querySelector('.frTick');if(t)t.checked=false;}});if(window.frTickCount)frTickCount();"
			+ "if(f&&action.Action==='createArea')f.reset();var dl=f&&f.closest('dialog');if(dl)setTimeout(function(){dl.close()},700);})"
			+ ".catch(function(){[].forEach.call(btns,function(b){b.disabled=false});if(m)m.textContent='Could not reach the receiver.'});return false;}"
			+ "function frChatPage(r){var x=/^(chat-[0-9a-f]{32})/.exec(r||'');return x?'/fieldrecords/chat/'+x[1]+'/':null;}"
			// "Start a chat" on a plant's page: since 2026-12-19 no code and no Async Cycle - POST /fieldchat/start makes it and the page opens it
			+ "function frChatStart(id,name){var m=document.getElementById('frChatMsg');if(m)m.textContent='Starting...';"
			+ "fetch('/fieldchat/start',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({'Record Id':id})})"
			+ ".then(function(r){return r.json()}).then(function(j){if(j.Status!=='Started'||!j['Chat Id']){if(m)m.textContent='Not started: '+(j.Reason||j.Status);return;}"
			+ "location.href='/fieldrecords/chat/'+j['Chat Id']+'/';})"
			+ ".catch(function(){if(m)m.textContent='Could not reach the receiver.'});return false;}"
			// the photo overlay: a link around a photo opens it over the page; a click or Escape closes it
			+ "function frLb(src){var d=document.createElement('div');d.id='frLb';d.innerHTML='<span class=\"x\">&times;</span><img alt=\"photo\">';d.querySelector('img').src=src;"
			+ "d.onclick=function(){d.remove()};document.body.appendChild(d);}"
			+ "document.addEventListener('click',function(e){var a=e.target.closest?e.target.closest('a'):null;if(!a||!a.querySelector('img')||!/\\.jpe?g$/i.test(a.pathname)||e.ctrlKey||e.metaKey||e.shiftKey)return;"
			+ "e.preventDefault();frLb(a.href);});"
			+ "document.addEventListener('keydown',function(e){var d=document.getElementById('frLb');if(d&&e.key==='Escape')d.remove();});"
			+ "function frInputPage(r){var x=/^(in-[0-9a-f]{8})/.exec(r);return x?'/fieldrecords/inputs/'+x[1]+'/':null;}"
			+ "function frPhoto(inputId,fileId,msgId){var code=frCode();if(!code)return false;var f=document.getElementById(fileId).files[0];var m=document.getElementById(msgId);"
			+ "if(!f){alert('Take or choose a photo first.');return false;}if(m)m.textContent='Getting the photo ready...';"
			+ "var img=new Image();img.onload=function(){var k=Math.min(1,1600/Math.max(img.width,img.height));var c=document.createElement('canvas');"
			+ "c.width=Math.round(img.width*k);c.height=Math.round(img.height*k);c.getContext('2d').drawImage(img,0,0,c.width,c.height);URL.revokeObjectURL(img.src);"
			+ "c.toBlob(function(b){if(m)m.textContent='Sending...';fetch('/fieldinputphoto'+(inputId?'?input='+inputId:''),{method:'POST',headers:{'X-Totp-Code':code,'Content-Type':'image/jpeg'},body:b})"
			+ ".then(function(r){return r.json()}).then(function(j){if(j.Status!=='Received'){if(m)m.textContent='Not sent: '+(j.Reason||j.Status);return;}"
			+ "frQAdd(j['Action Id'],inputId?'Another photo of an input':'A new input from its photo','input');if(m)m.textContent='Queued - Annabelle checks the code, then Claude reads the label. You can carry on.';})"
			+ ".catch(function(){if(m)m.textContent='Could not reach the receiver.'});},'image/jpeg',0.85);};"
			+ "img.onerror=function(){if(m)m.textContent='That photo cannot be read here - try a JPEG.';};img.src=URL.createObjectURL(f);return false;}"
			+ "document.addEventListener('DOMContentLoaded',function(){['frCode','frCode2','frCode3','frCode4','frCode5'].forEach(function(i){var c=document.getElementById(i);if(c){c.value='';c.addEventListener('input',function(){window.frCodeAt=Date.now()})}});frQDraw();frQPoll();});"
			// the Irrigate / Fertilize popup (careDialog)
			+ "function frPad(n){return(n<10?'0':'')+n}"
			+ "function frCare(kind,id,name,litres){var d=document.getElementById('frCareD');if(!d)return;var f=d.querySelector('form');f.dataset.kind=kind;f.dataset.id=id;f.dataset.area='';f.dataset.ids='';"
			+ "document.getElementById('frCareT').textContent=(kind==='Irrigated'?'Irrigate ':'Fertilize ')+name;"
			+ "d.querySelectorAll('.irr').forEach(function(e){e.style.display=kind==='Irrigated'?'':'none'});d.querySelectorAll('.fer').forEach(function(e){e.style.display=kind==='Irrigated'?'none':''});"
			+ "f.litres.value=litres||'';f.note.value='';document.getElementById('frRows').innerHTML='';frRow();var t=new Date();"
			+ "f.time.value=t.getFullYear()+'-'+frPad(t.getMonth()+1)+'-'+frPad(t.getDate())+'T'+frPad(t.getHours())+':'+frPad(t.getMinutes());"
			+ "document.getElementById('frCareMsg').textContent='';d.showModal();return false;}"
			// the same popup for every plant and bed in an area at once (2026-12-11, Ari: "I just irrigated 20 L on every tree")
			+ "function frCareArea(kind,area,n){frCare(kind,'',area+' - all '+n,null);document.getElementById('frCareD').querySelector('form').dataset.area=area;return false;}"
			// the Today page (2026-12-19): the same, for just the plants and beds due today
			+ "function frCareSome(kind,area,ids,label){frCare(kind,'',area+' - '+label,null);var f=document.getElementById('frCareD').querySelector('form');f.dataset.area=area;f.dataset.ids=ids.join('\\n');return false;}"
			+ "function frRow(){var r=document.getElementById('frRowT').content.firstElementChild.cloneNode(true);var i=r.querySelector('.in'),u=r.querySelector('.un');"
			+ "i.onchange=function(){var o=i.options[i.selectedIndex];if(o&&o.dataset.unit)u.value=o.dataset.unit};i.onchange();document.getElementById('frRows').appendChild(r);return false;}"
			+ "function frCareSend(f){var a=f.dataset.area?{Action:'careArea',Area:f.dataset.area}:{Action:'addCare','Record Id':f.dataset.id};if(f.dataset.area&&f.dataset.ids)a['Record Ids']=f.dataset.ids.split('\\n');a.Kind=f.dataset.kind;a.Time=f.time.value;a.Note=f.note.value;"
			+ "if(a.Kind==='Irrigated'){a.Litres=parseFloat(f.litres.value);if(!(a.Litres>0)){alert('How many litres?');return false;}}"
			+ "else{a.Inputs=[];var bad=false;document.querySelectorAll('#frRows .row').forEach(function(r){var i=r.querySelector('.in').value,n=parseFloat(r.querySelector('.amt').value);"
			+ "if(!i)return;if(!(n>0)){bad=true;return;}a.Inputs.push({'Input Id':i,Amount:n,Unit:r.querySelector('.un').value})});"
			+ "if(bad){alert('Give an amount for each fertilizer.');return false;}if(!a.Inputs.length){alert('Choose a fertilizer.');return false;}}"
			+ "return frAct(a,'frCareMsg');}"
			// the camera button (2026-12-18): a photo of a plant or bed, and a note, -> /fieldplantphoto -> a visit Claude analyses
			+ "function frShot(id,name){var d=document.getElementById('frShotD');if(!d)return false;var f=d.querySelector('form');f.dataset.id=id;f.dataset.name=name;f.reset();"
			+ "document.getElementById('frShotT').textContent='Photo of '+name;document.getElementById('frShotMsg').textContent='';d.showModal();return false;}"
			+ "function frShotSend(f){var code=frCode();if(!code)return false;var file=f.photo.files[0],m=document.getElementById('frShotMsg');"
			+ "if(!file){alert('Take or choose a photo first.');return false;}var b=f.querySelector('button');b.disabled=true;m.textContent='Getting the photo ready...';"
			+ "var img=new Image();img.onload=function(){var k=Math.min(1,1600/Math.max(img.width,img.height));var c=document.createElement('canvas');"
			+ "c.width=Math.round(img.width*k);c.height=Math.round(img.height*k);c.getContext('2d').drawImage(img,0,0,c.width,c.height);URL.revokeObjectURL(img.src);"
			+ "c.toBlob(function(blob){m.textContent='Sending...';fetch('/fieldplantphoto?record='+encodeURIComponent(f.dataset.id)+'&note='+encodeURIComponent(f.note.value),{method:'POST',headers:{'X-Totp-Code':code,'Content-Type':'image/jpeg'},body:blob})"
			+ ".then(function(r){return r.json()}).then(function(j){b.disabled=false;if(j.Status!=='Received'){m.textContent='Not sent: '+(j.Reason||j.Status);return;}"
			+ "frQAdd(j['Action Id'],'Photo of '+f.dataset.name);m.textContent='Queued - Annabelle adds it at the next Async Cycle, then Claude looks at it.';setTimeout(function(){f.closest('dialog').close()},900);})"
			+ ".catch(function(){b.disabled=false;m.textContent='Could not reach the receiver.'});},'image/jpeg',0.85);};"
			+ "img.onerror=function(){b.disabled=false;m.textContent='That photo cannot be read here - try a JPEG.';};img.src=URL.createObjectURL(file);return false;}"
			// "Add Rainfall" on the Today page (2026-12-20): the day (today first), the mm, a note
			+ "function frRain(){var d=document.getElementById('frRainD');if(!d)return false;var f=d.querySelector('form');f.reset();var t=new Date();"
			+ "f.date.value=t.getFullYear()+'-'+frPad(t.getMonth()+1)+'-'+frPad(t.getDate());f.date.max=f.date.value;document.getElementById('frRainMsg').textContent='';d.showModal();f.mm.focus();return false;}"
			+ "function frRainSend(f){var mm=parseFloat(String(f.mm.value).replace(',','.'));if(!(mm>0)){alert('How many mm of rain?');return false;}"
			+ "return frAct({Action:'addRainfall',Date:f.date.value,mm:mm,Note:f.note.value},'frRainMsg');}"
			// new beds, trees or plants on an area's page (2026-12-31, addDialog)
			+ "function frAdd(){var d=document.getElementById('frAddD'),f=d.querySelector('form');f.names.value='';document.getElementById('frAddMsg').textContent='';d.showModal();f.names.focus();return false;}"
			+ "function frAddSend(f){var n=f.names.value.split('\\n').map(function(x){return x.trim()}).filter(Boolean);if(!n.length){alert('Write at least one name.');return false;}"
			+ "return frAct({Action:'createSubjects',Area:f.dataset.area,Type:f.type.value,Names:n,Size:f.size.value},'frAddMsg');}"
			// a day of the accepted schedule was clicked (2026-12-31, dayDialog): cancel it, modify it, or put a cancelled one back
			+ "function frDay(b){var d=document.getElementById('frDayD');if(!d)return false;var f=d.querySelector('form'),x=b.dataset,off=x.off==='1',t=f.dataset.today,code=document.getElementById('frCode5'),had=code.value;f.reset();code.value=had;f.dataset.area=x.area;f.dataset.day=x.day;f.dataset.what='';"
			+ "document.getElementById('frDayT').textContent=x.area+' - '+x.when;document.getElementById('frDayS').textContent=(off?'Cancelled: ':'Scheduled: ')+x.litres+' L each'+(x.note?' - '+x.note:'');"
			+ "[].forEach.call(f.day.options,function(o){o.hidden=o.disabled=o.value<t&&(off||o.value!==x.day)});f.day.value=off&&x.day<t?t:x.day;f.litres.value=x.litres;"
			+ "document.getElementById('frDayC').style.display=off?'none':'';document.getElementById('frDayB').textContent=off?'Put it back':'Save changes';document.getElementById('frDayMsg').textContent='';d.showModal();return false;}"
			+ "function frDaySend(f){var stop=f.dataset.what==='cancel';f.dataset.what='';var a={Action:stop?'cancelScheduleDay':'modifyScheduleDay','Created Ms':+f.dataset.ms,Area:f.dataset.area,Day:f.dataset.day,Note:f.note.value};"
			+ "if(!stop){a['New Day']=f.day.value;a.Litres=parseFloat(String(f.litres.value).replace(',','.'));if(!(a.Litres>0)){alert('How many litres for each plant?');return false;}}return frAct(a,'frDayMsg');}"
			// "Generate Irrigation Schedule" on the Today page (2026-12-27): ask, then wait until it is made and show it
			+ "function frPlan(f){var b=f.querySelector('button'),m=document.getElementById('frPlanMsg');b.disabled=true;m.textContent='Asking Claude...';"
			+ "fetch('/fieldirrigation/start',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({Note:f.note.value})})"
			+ ".then(function(r){return r.json()}).then(function(j){if(j.Status!=='Thinking'){b.disabled=false;m.textContent='Not made: '+(j.Reason||j.Status);return;}frPlanWait();})"
			+ ".catch(function(){b.disabled=false;m.textContent='Could not reach the receiver.'});return false;}"
			+ "function frPlanWait(){var m=document.getElementById('frPlanMsg');m.textContent='Claude is working out the week - this can take a few minutes. It opens here when it is ready.';"
			+ "setTimeout(function(){fetch('/fieldrecords/irrigation.json').then(function(r){return r.json()}).then(function(j){if(j.Pending){frPlanWait();return;}if(j.Error){m.textContent='Not made: '+j.Error;document.getElementById('frPlanB').disabled=false;return;}"
			+ "try{sessionStorage.setItem('frPlanShow','1')}catch(e){}location.reload();}).catch(frPlanWait);},4000);}"
			+ "</script>";

	private static final String CODE_BOX = "<form onsubmit=\"return false\"><label class=\"m\" for=\"frCode\">6-digit code (for changes)</label>"
			+ "<input id=\"frCode\" inputmode=\"numeric\" maxlength=\"6\" size=\"7\" autocomplete=\"one-time-code\"></form>";

	private final FieldPacketSettings settings;

	public FieldRecordPages(FieldPacketSettings s) {
		settings = s;
	}

	public void handle(HttpExchange ex) throws IOException {
		String path = ex.getRequestURI().getPath().substring("/fieldrecords".length());
		if (path.isEmpty()) {
			redirect(ex, "/fieldrecords/");
			return;
		}
		String[] parts = path.replaceAll("^/+", "").split("/");
		if (path.equals("/")) {
			html(ex, 200, indexPage());
			return;
		}
		// "Send this area again" (2026-12-02, per area since 2026-12-03): send an area's records to
		// devices.digitalstables.com again. No code, like the water networks' button: it only sends this Teleonome's
		// own records to its own customer page. POST /fieldrecords/digitalstables/<area>
		// The Digital Stables page (2026-12-03, the title bar's "Digital Stables" button): what is there, area by area.
		// POST /fieldrecords/digitalstables/ sends everything again, POST /fieldrecords/digitalstables/<area> one area.
		if (path.equals("/digitalstables")) {
			redirect(ex, "/fieldrecords/digitalstables/");
			return;
		}
		if (path.startsWith("/digitalstables/") && "POST".equals(ex.getRequestMethod())) {
			String area = path.substring("/digitalstables/".length());
			try {
				if (area.isEmpty()) com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.requestResend();
				else com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.requestResend(area);
			} catch (Exception e) {
				html(ex, 500, page("Not sent", "<p class=\"msg\">" + esc(e.getClass().getSimpleName() + ": " + e.getMessage()) + "</p>"));
				return;
			}
			String q = ex.getRequestURI().getRawQuery();
			redirect(ex, "/fieldrecords/digitalstables/" + (q == null ? "" : "?" + q));
			return;
		}
		if (path.equals("/digitalstables/")) {
			html(ex, 200, digitalStablesPage(ex.getRequestURI().getRawQuery()));
			return;
		}
		// Inputs (2026-12-03): /inputs/, /inputs/<input id>/, /inputs/<input id>/<photo>
		if (parts[0].equals("inputs")) {
			if (parts.length == 1) {
				if (!path.endsWith("/")) redirect(ex, "/fieldrecords/inputs/");
				else html(ex, 200, inputsPage());
				return;
			}
			JSONObject input = FieldInputs.read(settings, parts[1]);
			if (input == null) {
				html(ex, 404, page("No such input", "<nav><a href=\"/fieldrecords/inputs/\">Inputs</a></nav><p>There is no input " + esc(parts[1]) + ".</p>"));
				return;
			}
			if (parts.length == 2) {
				if (!path.endsWith("/")) redirect(ex, "/fieldrecords/inputs/" + parts[1] + "/");
				else html(ex, 200, inputPage(input));
				return;
			}
			File photo = FieldInputs.photo(settings, parts[1], parts[2]);
			if (photo == null) html(ex, 404, "<p>No such photo.</p>");
			else file(ex, photo);
			return;
		}
		if (path.equals("/subjects.json")) {
			json(ex, subjectsJson());
			return;
		}
		// what Claude is doing now, for the Home page's AI banner (2026-12-04, AiActivity)
		if (path.equals("/ai.json")) {
			json(ex, AiActivity.status().toString());
			return;
		}
		if (path.equals("/irrigation.json")) {   // whether the weekly schedule is being made (2026-12-27), for the Today page
			json(ex, new JSONObject().put("Pending", IrrigationSchedule.pending()).put("Error", IrrigationSchedule.read(settings).optString("Error")).toString());
			return;
		}
		if (path.equals("/analysis")) {
			html(ex, 200, analysisPage());
			return;
		}
		if (path.equals("/analysis/log")) {
			html(ex, 200, analysisLogPage());
			return;
		}
		// a chat with Claude about a plant (2026-12-05, FieldChats): /chat/<chat id>/ and /chat/<chat id>/json
		if (parts[0].equals("chat") && parts.length >= 2) {
			JSONObject chat = FieldChats.read(settings, parts[1]);
			if (chat == null) {
				html(ex, 404, page("No such chat", "<nav><a href=\"/fieldrecords/\">Field Records</a></nav><p>There is no such chat.</p>"));
			} else if (parts.length >= 3 && parts[2].equals("json")) {
				json(ex, chatJson(chat).toString());
			} else if (!path.endsWith("/")) {
				redirect(ex, "/fieldrecords/chat/" + parts[1] + "/");
			} else {
				html(ex, 200, chatPage(chat));
			}
			return;
		}
		if (path.equals("/settings")) {
			redirect(ex, "/fieldrecords/settings/");
			return;
		}
		if (path.equals("/settings/")) {
			html(ex, 200, areaSettingsPage());
			return;
		}
		if (path.equals("/new-area")) {
			html(ex, 200, page("+ Area", "<h1>New area</h1>" + CODE_BOX + newAreaForm()));
			return;
		}
		if (path.equals("/today")) {
			redirect(ex, "/fieldrecords/today/");
			return;
		}
		if (path.equals("/today/")) {   // the Home page's "Today" pill (2026-12-19)
			html(ex, 200, todayPage());
			return;
		}
		if (parts[0].equals("area") && parts.length >= 3 && parts[2].equals("calendar")) {
			html(ex, 200, calendarPage(parts[1], ex.getRequestURI().getRawQuery()));
			return;
		}
		if (parts[0].equals("area") && parts.length >= 2) {
			html(ex, 200, areaPage(parts[1]));
			return;
		}
		if (parts[0].equals("arrivals")) {
			if (parts.length == 1) {
				html(ex, 200, arrivalsPage());
				return;
			}
			File d = FieldSubjects.arrivalDir(settings, parts[1]);
			if (parts.length == 3 && d != null && parts[2].matches("[A-Za-z0-9_.-]+\\.jpg") && new File(d, parts[2]).isFile()) {
				file(ex, new File(d, parts[2]));
				return;
			}
			html(ex, 404, "<p>No such arrival.</p>");
			return;
		}
		if (parts.length == 1 && !path.endsWith("/")) {
			redirect(ex, "/fieldrecords/" + parts[0] + "/");
			return;
		}
		if (parts.length == 1) {
			File f = FieldSubjects.recordFile(settings, parts[0]);
			if (f == null) {
				html(ex, 404, "<p>No such plant or bed.</p>");
				return;
			}
			html(ex, 200, recordPage(read(f)));
			return;
		}
		File f = parts.length == 2 ? FieldPacketStore.recordFile(settings, parts[0], parts[1]) : null;
		if (f == null) {
			html(ex, 404, "<p>No such file.</p>");
			return;
		}
		file(ex, f);
	}

	// ---------------------------------------------------------------- pages

	private String indexPage() throws IOException {
		StringBuilder sb = new StringBuilder(titleBar("Field Records", "", "Field Records"));
		List<JSONObject> arrivals = FieldSubjects.arrivals(settings);
		sb.append("<div class=\"card\"><h2><a href=\"arrivals/\">Arrivals</a> ").append(arrivals.isEmpty() ? "" : "<span class=\"badge\">" + arrivals.size() + "</span>")
				.append("</h2><div class=\"m\">").append(arrivals.isEmpty() ? "Nothing waiting to be filed." : "Visits waiting to be filed into a plant or bed.").append("</div></div>");
		JSONArray areas = FieldSubjects.areas(settings);
		List<JSONObject> subjects = FieldSubjects.subjects(settings);
		sb.append("<h2>Areas</h2><div class=\"grid\">");
		for (int i = 0; i < areas.length(); i++) {
			String a = areas.getJSONObject(i).optString("Name");
			int n = 0;
			for (JSONObject r : subjects) if (a.equals(r.optString("Area"))) n++;
			sb.append("<div class=\"card\"><h2><a href=\"area/").append(enc(a)).append("/\">").append(esc(a)).append("</a></h2><div class=\"m\">")
					.append(n).append(n == 1 ? " plant or bed" : " plants and beds").append("</div></div>");
		}
		if (areas.length() == 0) sb.append("<div class=\"m\">No areas yet. Make one below - the Orangerie, the Greenhouse, the Potager...</div>");
		sb.append("</div>");
		StringBuilder none = new StringBuilder();
		for (JSONObject r : subjects) if (r.optString("Area").isEmpty()) none.append(subjectCard(r));
		if (none.length() > 0) sb.append("<h2 style=\"margin-top:16px\">Not in an area</h2><div class=\"m\">Open one and use Move to give it an area.</div>").append(none);
		sb.append("<div class=\"card\"><h2><a href=\"analysis\">Analysis</a></h2><div class=\"m\">Claude's interpretation of each visit: API key, model, on/off.</div></div>");
		sb.append("<div class=\"card\"><h2>+ Area</h2>").append(CODE_BOX).append(newAreaForm()).append("</div>");
		if (none.length() > 0) sb.append(careDialog());
		return page("Field Records", sb.toString());
	}

	private String newAreaForm() {
		return "<form onsubmit=\"return frAct({Action:'createArea',Name:this.n.value},'frNewArea')\"><input name=\"n\" placeholder=\"e.g. Orangerie\" maxlength=\"40\" required>"
				+ "<button>Create area</button></form><div id=\"frNewArea\" class=\"msg\"></div>";
	}

	// "+ Add beds, trees or plants" on an area's page (2026-12-31): the type, a name per line, and a size for all of them.
	private static String addDialog(String area) {
		return "<dialog id=\"frAddD\"><form onsubmit=\"return frAddSend(this)\" style=\"display:block\" data-area=\"" + esc(area) + "\"><h2>Add to " + esc(area) + "</h2><div class=\"fi\">"
				+ "<label>Type</label><select name=\"type\"><option>Bed</option><option>Tree</option><option>Plant</option></select>"
				+ "<label>Names, one per line</label><textarea name=\"names\" rows=\"5\" placeholder=\"" + esc(area) + " Bed 1&#10;" + esc(area) + " Bed 2\"></textarea>"
				+ "<label>Size (optional)</label><input name=\"size\" maxlength=\"80\" placeholder=\"e.g. 2.4 x 1.2 m, the same for all of them\">"
				+ "<label for=\"frCode5\">6-digit code</label><input id=\"frCode5\" inputmode=\"numeric\" maxlength=\"6\" autocomplete=\"one-time-code\"></div>"
				+ "<div class=\"cb\"><button>Add</button><button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Close</button></div>"
				+ "<div id=\"frAddMsg\" class=\"msg\"></div></form></dialog>";
	}

	private static final String SORT_PILLS = "<div class=\"tbb\" id=\"frSortB\" style=\"align-items:center;margin:12px 0\"><span class=\"m\">Sort</span>"
			+ "<a href=\"#\" data-s=\"name\" class=\"on\" onclick=\"return frSort('name')\">A&ndash;Z</a>"
			+ "<a href=\"#\" data-s=\"latest\" onclick=\"return frSort('latest')\" title=\"newest soil sample, photo or own care first; care given to the whole area or in a care round does not count\">Latest activity</a></div>";
	// The cards arrive in A-Z order; data-i keeps that order, for ties and for going back to it.
	private static final String SORT_SCRIPT = "<script>"
			+ "function frSort(by){var box=document.getElementById('frCards'),c=Array.prototype.slice.call(box.children);"
			+ "c.forEach(function(x,i){if(!x.hasAttribute('data-i'))x.setAttribute('data-i',i)});"
			+ "function v(x,k){return Number(x.getAttribute(k))}"
			+ "c.sort(function(x,y){return (by==='latest'?v(y,'data-t')-v(x,'data-t'):0)||v(x,'data-i')-v(y,'data-i')});"
			+ "c.forEach(function(x){box.appendChild(x)});"
			+ "document.querySelectorAll('#frSortB a').forEach(function(a){a.className=a.getAttribute('data-s')===by?'on':''});"
			+ "try{localStorage.setItem('frSort',by)}catch(e){}return false;}"
			+ "try{if(localStorage.getItem('frSort')==='latest')frSort('latest')}catch(e){}"
			+ "</script>";

	private String areaPage(String area) throws IOException {
		if (!FieldSubjects.areaExists(settings, area)) return page("No such area", "<nav><a href=\"/fieldrecords/\">Field Records</a></nav><p>There is no area " + esc(area) + ".</p>");
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav>" + titleBar(esc(area), "area/" + area + "/", area) + areaPills(area, false));
		List<JSONObject> here = new ArrayList<JSONObject>();
		for (JSONObject r : FieldSubjects.subjects(settings)) if (area.equals(r.optString("Area"))) here.add(r);
		int n = here.size();
		JSONObject areaJson = null;
		JSONArray all = IrrigationSchedule.areas(settings);
		for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).optString("Name").equals(area)) areaJson = all.getJSONObject(i);
		if (areaJson != null) sb.append(careStatus(FieldSubjects.areaCare(areaJson, here, FieldSubjects.dayTemperature(settings), FieldSubjects.rainDays(settings))));
		sb.append("<div class=\"cb\"><button class=\"cbad rec\" onclick=\"return frAdd()\">+ Add beds, trees or plants</button></div>").append(addDialog(area));
		if (n > 0) {
			// whole-area care (2026-12-11): one action, an entry on every plant and bed here, all or nothing;
			// at the top of the page (2026-12-14, Ari: at the bottom it was lost below the plant cards)
			String aj = jsString(area);
			sb.append("<div class=\"card\"><h2>Every ").append(n == 1 ? "plant" : n + " plants and beds").append(" in ").append(esc(area)).append("</h2><div class=\"cb\">")
					.append("<button class=\"cbad irr\" onclick=\"return frCareArea('Irrigated',").append(aj).append(",").append(n).append(")\">").append(ICON_DROP).append("Irrigate all</button>")
					.append("<button class=\"cbad\" onclick=\"return frCareArea('Fertilized',").append(aj).append(",").append(n).append(")\">").append(ICON_SPROUT).append("Fertilize all</button>")
					.append("</div><div class=\"m\">The same litres (or fertilizer) recorded on each one.</div></div>");
		}
		// A-Z, or latest activity first (2026-12-27, Ari: "yesterday I took soil samples on some of the trees, I don't
		// remember which"): sorted in the browser, which remembers the choice (localStorage frSort) for every area
		here.sort((x, y) -> x.optString("Plant").compareToIgnoreCase(y.optString("Plant")));
		if (n > 1) sb.append(SORT_PILLS);
		sb.append("<div id=\"frCards\">");
		for (JSONObject r : here) sb.append("<div data-t=\"").append(FieldSubjects.lastActivity(r)).append("\">").append(subjectCard(r)).append("</div>");
		sb.append("</div>");
		if (n > 1) sb.append(SORT_SCRIPT);
		if (n > 0) sb.append(careDialog());
		if (n == 0) sb.append("<p class=\"m\">No beds, trees or plants here yet. Add them with the button above, file one from <a href=\"/fieldrecords/arrivals/\">Arrivals</a>, or move one here from its page.</p>");
		String a = jsString(area);
		sb.append("<div class=\"card\"><h2>Change this area</h2>").append(CODE_BOX)
				.append("<form onsubmit=\"return frAct({Action:'renameArea',Name:").append(a).append(",'New Name':this.n.value},'frArea')\"><input name=\"n\" value=\"").append(esc(area)).append("\" maxlength=\"40\"><button>Rename</button></form>")
				.append("<form onsubmit=\"return confirm('Delete the area? Its plants and beds stay, with no area.') && frAct({Action:'deleteArea',Name:").append(a).append("},'frArea')\"><button class=\"sec\">Delete area</button></form>")
				.append("<div id=\"frArea\" class=\"msg\"></div>");
		if (areaJson != null) sb.append(areaCareForm(areaJson, "frArea"));
		sb.append("</div>");
		return page(area, sb.toString());
	}

	private String arrivalsPage() throws IOException {
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav>" + titleBar("Arrivals", "arrivals/", "Arrivals"));
		List<JSONObject> arrivals = FieldSubjects.arrivals(settings);
		if (arrivals.isEmpty()) return page("Arrivals", sb.append("<p class=\"m\">Nothing waiting. Visits for a plant or bed Annabelle already knows go straight to it.</p>").toString());
		sb.append("<p class=\"m\">Each visit below is waiting for you to say which plant or bed it is for.</p>").append(CODE_BOX);
		JSONArray areas = FieldSubjects.areas(settings);
		// "File several as new" (2026-12-04): tick visits, choose one area (or type a new one), one action for all
		StringBuilder areaOpts = new StringBuilder("<option value=\"\">No area</option>");
		for (int i = 0; i < areas.length(); i++) {
			String a = areas.getJSONObject(i).optString("Name");
			areaOpts.append("<option value=\"").append(esc(a)).append("\">").append(esc(a)).append("</option>");
		}
		// one button for all ticked visits (2026-12-14, Ari: "new plants are ok, I just don't want duplicates"): a visit whose
		// "An existing plant or bed..." box has a plant goes into it; the rest become new ones (a name Annabelle already has,
		// or two ticked with one name, go into the same plant - FieldSubjects.fileArrivals)
		sb.append("<div class=\"card\"><h2>File several at once</h2><div class=\"m\">Tick the visits below "
				+ "(<a href=\"#\" onclick=\"return frTickAll(true)\">tick all</a> &middot; <a href=\"#\" onclick=\"return frTickAll(false)\">untick all</a>)."
				+ " A visit with a plant chosen in its \"An existing plant or bed...\" box goes into that plant. The others become new plants or beds"
				+ " with the name in their own box, of the type and area chosen here. No duplicates: a name that already exists goes into that plant.</div>")
				.append("<form onsubmit=\"return frFileAll(this)\"><select name=\"t\"><option>Plant</option><option>Tree</option><option>Bed</option></select>")
				.append("<select class=\"frArea\" name=\"a\" onchange=\"this.form.na.style.display=this.value==='__new'?'':'none'\">").append(areaOpts)
				.append("<option value=\"__new\">New area...</option></select>")
				.append("<input name=\"na\" placeholder=\"New area name\" maxlength=\"40\" style=\"display:none\">")
				.append("<button>File ticked (<span class=\"frTickN\">0</span>)</button></form>")
				.append("<div id=\"frAll\" class=\"msg\"></div></div>")
				.append("<script>function frTickCount(){var k=document.querySelectorAll('.frTick:checked').length;document.querySelectorAll('.frTickN').forEach(function(n){n.textContent=k});}"
						+ "function frTickAll(on){document.querySelectorAll(on?'.card:not(.queued) .frTick':'.frTick').forEach(function(t){t.checked=on});frTickCount();return false;}"
						+ "document.addEventListener('change',function(e){if(e.target.classList.contains('frTick'))frTickCount();});"
						+ "function frFileAll(f){var list=[],bad=null;document.querySelectorAll('.frTick:checked').forEach(function(t){var c=t.closest('[data-arrival]');"
						+ "var n=c.querySelector('input[name=n]').value.trim(),r=c.querySelector('select[name=r]').value;if(r){list.push({'Arrival Id':c.dataset.arrival,'Record Id':r});return;}"
						+ "if(!n)bad='A ticked visit has no name.';list.push({'Arrival Id':c.dataset.arrival,Name:n});});"
						+ "if(bad){alert(bad);return false;}if(!list.length){alert('Tick the visits to file first.');return false;}"
						+ "var o=f.a.options[f.a.selectedIndex],isNew=f.a.value==='__new',area=isNew?f.na.value.trim():f.a.value;"
						+ "if(isNew&&!area){alert('Type the new area name.');return false;}"
						+ "return frAct({Action:'fileArrivals',Arrivals:list,Type:f.t.value,Area:area,'Create Area':isNew},'frAll');}</script>");
		List<JSONObject> subjects = FieldSubjects.subjects(settings);
		for (JSONObject arr : arrivals) {
			String id = arr.optString("Arrival Id");
			JSONObject v = arr.optJSONObject("Visit"), sug = arr.optJSONObject("Suggested");
			if (v == null) continue;
			if (sug == null) sug = new JSONObject();
			sb.append("<div class=\"card\" data-arrival=\"").append(esc(id)).append("\"><label class=\"m\" style=\"float:right\"><input type=\"checkbox\" class=\"frTick\"> tick</label><h2>")
					.append(esc(sug.optString("Name", "(no name)"))).append(" <span class=\"m\">").append(esc(sug.optString("Type"))).append("</span></h2>")
					.append("<div class=\"m\">").append(esc(shortTime(v.optString("Visit Time")))).append(" from ").append(esc(v.optString("Sender")))
					.append(sug.optString("Area").isEmpty() ? "" : ", suggested area " + esc(sug.optString("Area"))).append("</div>");
			if (!v.optString("Note").isEmpty()) sb.append("<p class=\"note\">").append(esc(v.optString("Note"))).append("</p>");
			JSONObject reading = lastReading(v);
			if (reading != null) sb.append("<div class=\"m\">").append(summary(reading)).append("</div>");
			JSONArray photos = v.optJSONArray("Photos");
			if (photos != null && photos.length() > 0) {
				sb.append("<div class=\"ph\">");
				for (int i = 0; i < photos.length(); i++) {
					String href = "/fieldrecords/arrivals/" + enc(id) + "/" + enc(photos.getJSONObject(i).optString("File"));
					sb.append("<a href=\"").append(href).append("\"><img loading=\"lazy\" src=\"").append(href).append("\" alt=\"photo\"></a>");
				}
				sb.append("</div>");
			}
			String msg = "frArr" + Math.abs(id.hashCode()), jid = jsString(id);
			// into an existing plant or bed
			sb.append("<form onsubmit=\"return frAct({Action:'fileArrival','Arrival Id':").append(jid).append(",'Record Id':this.r.value},'").append(msg).append("')\">")
					.append("<select name=\"r\" required><option value=\"\">An existing plant or bed...</option>");
			for (JSONObject r : subjects) {
				String rid = r.optString("Record Id");
				boolean sel = rid.equals(sug.optString("Record Id")) || rid.equals(FieldPacketStore.recordId(sug.optString("Name", "")));
				sb.append("<option value=\"").append(esc(rid)).append("\"").append(sel ? " selected" : "").append(">").append(esc(r.optString("Plant")))
						.append(r.optString("Area").isEmpty() ? "" : " (" + esc(r.optString("Area")) + ")").append("</option>");
			}
			sb.append("</select><button>File</button></form>");
			// or a new one
			sb.append("<form onsubmit=\"return frAct({Action:'fileArrival','Arrival Id':").append(jid).append(",Name:this.n.value,Type:this.t.value,Area:this.a.value},'").append(msg).append("')\">")
					.append("<input name=\"n\" value=\"").append(esc(sug.optString("Name"))).append("\" placeholder=\"New plant or bed\" required>")
					.append("<select name=\"t\"><option").append(FieldSubjects.TYPE_BED.equals(sug.optString("Type")) ? "" : " selected").append(">Plant</option><option>Tree</option><option")
					.append(FieldSubjects.TYPE_BED.equals(sug.optString("Type")) ? " selected" : "").append(">Bed</option></select>")
					.append(areaSelect("a", sug.optString("Area"), areas)).append("<button>File as new</button></form>")
					.append("<form onsubmit=\"return confirm('Discard this visit? It is kept in discarded/, not deleted.') && frAct({Action:'discardArrival','Arrival Id':").append(jid).append("},'").append(msg).append("')\"><button class=\"sec\">Discard</button></form>")
					.append("<div id=\"").append(msg).append("\" class=\"msg\"></div></div>");
		}
		return page("Arrivals", sb.toString());
	}

	// The plant's Edit card (2026-12-04, Ari): opened by the pencil beside its name, at the top - the code, then Name,
	// Size, Area and Delete, each its own action. (They were cards at the bottom, under the visits and analyses.)
	private String editCard(JSONObject r) throws IOException {
		String id = r.optString("Record Id"), area = r.optString("Area"), name = r.optString("Plant");
		return "<div id=\"frEdit\" class=\"card\" hidden><h2>Edit</h2>" + CODE_BOX
				+ "<form onsubmit=\"return frAct({Action:'renameSubject','Record Id':" + jsString(id) + ",Name:this.nm.value},'frEditMsg')\">"
				+ "<label class=\"m ed\">Name</label><input name=\"nm\" maxlength=\"60\" required value=\"" + esc(name) + "\"><button>Rename</button></form>"
				+ "<form onsubmit=\"return frAct({Action:'setSize','Record Id':" + jsString(id) + ",Size:this.z.value},'frEditMsg')\">"
				+ "<label class=\"m ed\">Size</label><input name=\"z\" maxlength=\"80\" value=\"" + esc(r.optString("Size")) + "\" placeholder=\"e.g. pot 50 L, 2 m canopy\"><button>Save</button></form>"
				+ "<form onsubmit=\"return frAct({Action:'moveSubject','Record Id':" + jsString(id) + ",Area:this.a.value},'frEditMsg')\">"
				+ "<label class=\"m ed\">Area</label>" + areaSelect("a", area, FieldSubjects.areas(settings)) + "<button>Move</button></form>"
				+ "<form onsubmit=\"return confirm(" + jsString("Delete " + name + " and all its visits? It is kept on Annabelle in plants-deleted/, not erased.") + ") && frAct({Action:'deleteSubject','Record Id':" + jsString(id) + "},'frEditMsg')\">"
				+ "<label class=\"m ed\"></label><button class=\"sec\">Delete " + esc(name) + "</button></form>"
				+ "<div class=\"m\">Size helps Claude say how many litres. Changes are done at the next Async Cycle.</div><div id=\"frEditMsg\" class=\"msg\"></div></div>";
	}

	private String recordPage(JSONObject r) throws IOException {
		String id = r.optString("Record Id"), area = r.optString("Area");
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a>"
				+ (area.isEmpty() ? "" : " &rsaquo; <a href=\"/fieldrecords/area/" + enc(area) + "/\">" + esc(area) + "</a>")
				+ " &middot; <a href=\"record.json\">record.json</a></nav>"
				+ titleBar(esc(r.optString("Plant")) + " <span class=\"m\">" + esc(r.optString("Record Type", "Plant"))
						+ "</span> <a href=\"#\" class=\"pen\" title=\"Edit name, size, area\" aria-label=\"Edit\" onclick=\"var f=document.getElementById('frEdit');f.hidden=!f.hidden;return false\">&#9998;</a>", id + "/", r.optString("Plant"))
				+ "<p class=\"m\">" + (area.isEmpty() ? "Not in an area" : "In " + esc(area)) + (r.optString("Size").isEmpty() ? "" : " &middot; " + esc(r.optString("Size")))
				+ " &middot; record since " + esc(r.optString("Created")) + "</p>"
				+ "<p>" + irrigationLabel(r) + "</p>"
				+ editCard(r)
				+ careBadges(r) + careDialog() + chatCard(r));
		JSONArray visits = r.optJSONArray("Visits");
		if (visits == null) visits = new JSONArray();
		boolean any = false;
		StringBuilder table = new StringBuilder("<table><tr><th>Visit</th>");
		for (String[] c : VALUES) table.append("<th>").append(c[1]).append("</th>");
		table.append("</tr>");
		for (int i = 0; i < visits.length(); i++) {
			JSONObject reading = lastReading(visits.getJSONObject(i));
			if (reading == null) continue;
			any = true;
			table.append("<tr><td>").append(esc(shortTime(visits.getJSONObject(i).optString("Visit Time")))).append("</td>");
			for (String[] c : VALUES) table.append("<td>").append(num(reading, c[0], Integer.parseInt(c[2]))).append("</td>");
			table.append("</tr>");
		}
		table.append("</table><div class=\"m\">The last reading of each visit. * N, P, K are estimated by the probe from EC, not measured.</div>");
		if (any) sb.append("<div class=\"card\"><h2>Soil over time</h2>").append(table).append("</div>");

		for (int i = visits.length() - 1; i >= 0; i--) {
			JSONObject v = visits.getJSONObject(i);
			sb.append("<div class=\"card\"><h2>").append(esc(shortTime(v.optString("Visit Time")))).append("</h2>")
					.append("<div class=\"m\">From ").append(esc(v.optString("Sender"))).append(", received ").append(esc(v.optString("Received"))).append("</div>");
			if (!v.optString("Note").isEmpty()) sb.append("<p class=\"note\">").append(esc(v.optString("Note"))).append("</p>");
			JSONArray readings = v.optJSONArray("Readings");
			if (readings != null && readings.length() > 0) {
				sb.append("<table><tr><th>Reading</th>");
				for (String[] c : VALUES) sb.append("<th>").append(c[1]).append("</th>");
				sb.append("</tr>");
				for (int j = 0; j < readings.length(); j++) {
					JSONObject rd = readings.getJSONObject(j);
					sb.append("<tr><td>").append(esc(shortTime(rd.optString("time")))).append("</td>");
					for (String[] c : VALUES) sb.append("<td>").append(num(rd, c[0], Integer.parseInt(c[2]))).append("</td>");
					sb.append("</tr>");
				}
				sb.append("</table>");
			}
			sb.append(thumbs(id, v, 100));
			JSONArray analyses = v.optJSONArray("Analyses");
			if (analyses == null || analyses.length() == 0) {
				sb.append("<div class=\"m\">No analysis yet").append(analysisOn() ? " - it is made after the next Async Cycle." : " (analysis is off: see FieldPackets/analysis.properties).").append("</div>");
			} else {
				for (int j = 0; j < analyses.length(); j++) {
					JSONObject a = analyses.getJSONObject(j);
					sb.append("<div class=\"m\">Analysis ").append(esc(a.optString("Created"))).append(" by ").append(esc(a.optString("Model"))).append("</div>")
							.append("<div class=\"an\">").append(esc(a.optString("Text"))).append("</div>");
				}
			}
			sb.append("</div>");
		}
		sb.append("<div class=\"card\"><h2>Care</h2>");
		JSONArray care = r.optJSONArray("Care");
		if (care == null || care.length() == 0) sb.append("<div class=\"m\">Nothing recorded yet - use Irrigate or Fertilize above.</div>");
		for (int i = (care == null ? 0 : care.length()) - 1; i >= 0; i--) {
			JSONObject c = care.getJSONObject(i);
			sb.append("<div style=\"margin:6px 0\"><b>").append(esc(c.optString("Time"))).append("</b> ").append(careText(c))
					.append(c.optString("Note").isEmpty() ? "" : "<div class=\"note m\">" + esc(c.optString("Note")) + "</div>")
					.append(" <a href=\"#\" class=\"m\" onclick=\"return confirm('Delete this entry?') && frAct({Action:'deleteCare','Record Id':").append(jsString(id))
					.append(",'Care Id':").append(jsString(c.optString("Care Id"))).append("},'frCareList')\">delete</a></div>");
		}
		sb.append("<div id=\"frCareList\" class=\"msg\"></div></div>");
		return page(r.optString("Plant"), sb.toString());
	}

	// "Chat with Claude" on a plant's page (2026-12-05): Start a chat, and its earlier chats.
	private String chatCard(JSONObject r) throws IOException {
		String id = r.optString("Record Id"), name = r.optString("Plant");
		StringBuilder sb = new StringBuilder("<div class=\"card\"><h2>Chat with Claude</h2>");
		if (!analysisOn()) {
			sb.append("<div class=\"m\">Claude is off - turn it on in <a href=\"/fieldrecords/analysis\">Analysis</a>.</div>");
		} else {
			sb.append("<div class=\"m\">Ask Claude about ").append(esc(name)).append(". It is given this page as it is now: the readings, notes, analyses, care and the newest photos. "
					+ "It opens at once.</div>")
					.append("<div class=\"cb\"><button onclick=\"return frChatStart(").append(jsString(id)).append(",").append(jsString(name)).append(")\">Start a chat</button></div>")
					.append("<div id=\"frChatMsg\" class=\"msg\"></div>");
		}
		List<JSONObject> chats = FieldChats.forRecord(settings, id);
		for (int i = 0; i < chats.size() && i < 5; i++) {
			JSONObject c = chats.get(i);
			JSONArray m = c.optJSONArray("Messages");
			String first = m != null && m.length() > 0 ? m.getJSONObject(0).optString("Text") : "";
			int n = FieldChats.questions(c);
			sb.append("<div style=\"margin:4px 0\"><a href=\"/fieldrecords/chat/").append(enc(c.optString("Chat Id"))).append("/\">").append(esc(c.optString("Created"))).append("</a> <span class=\"m\">")
					.append(n).append(n == 1 ? " question" : " questions").append(FieldChats.open(c) ? "" : ", closed")
					.append(first.isEmpty() ? "" : " - " + esc(first.length() > 80 ? first.substring(0, 80) + "..." : first)).append("</span></div>");
		}
		return sb.append("</div>").toString();
	}

	// What the chat page polls: everything but the record snapshot.
	private static JSONObject chatJson(JSONObject chat) {
		JSONObject j = new JSONObject(chat.toString());
		j.remove("Context");
		j.put("Open", FieldChats.open(chat));
		return j;
	}

	// One chat (2026-12-05): its messages, what Claude was given, and the question box while it is open. Questions go
	// to POST /fieldchat/<chat id> (FieldRecordChat); the page polls /json until the answer is in.
	private String chatPage(JSONObject chat) throws IOException {
		String rid = chat.optString("Record Id"), cid = chat.optString("Chat Id");
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a> &rsaquo; <a href=\"/fieldrecords/")
				.append(enc(rid)).append("/\">").append(esc(chat.optString("Plant"))).append("</a></nav>")
				.append("<h1>Chat about ").append(esc(chat.optString("Plant"))).append("</h1>")
				.append("<p class=\"m\">Started ").append(esc(chat.optString("Created"))).append(" &middot; open for ").append(FieldChats.OPEN_FOR_MS / 3600000)
				.append(" hours or ").append(FieldChats.MAX_QUESTIONS).append(" questions</p>");
		sb.append("<details class=\"card\"><summary>What Claude was given</summary>");
		JSONArray photos = chat.optJSONArray("Photos");
		if (photos != null && photos.length() > 0) {
			sb.append("<div class=\"ph\">");
			for (int i = 0; i < photos.length(); i++) {
				String href = "/fieldrecords/" + enc(rid) + "/" + enc(photos.getJSONObject(i).optString("File"));
				sb.append("<a href=\"").append(href).append("\"><img loading=\"lazy\" src=\"").append(href).append("\" alt=\"photo\"></a>");
			}
			sb.append("</div>");
		}
		sb.append("<div class=\"note m\">").append(esc(chat.optString("Context"))).append("</div></details>");
		sb.append("<div id=\"frChat\"></div><div id=\"frChatWait\" class=\"m\" hidden>Claude is thinking...</div>")
				.append("<form id=\"frChatBox\" onsubmit=\"return frChatAsk()\" style=\"display:block\"><textarea name=\"q\" rows=\"3\" maxlength=\"").append(FieldChats.MAX_QUESTION_CHARS)
				.append("\" placeholder=\"Ask about ").append(esc(chat.optString("Plant"))).append("...\"></textarea><div class=\"cb\"><button>Send</button></div></form>")
				.append("<div id=\"frChatErr\" class=\"msg\"></div>");
		sb.append("<script>var frCid=").append(JSONObject.quote(cid)).append(";")
				.append("function frMd(t){return frEsc(t).replace(/\\*\\*([^*\\n]+)\\*\\*/g,'<b>$1</b>').replace(/^#+ +(.*)$/gm,'<b>$1</b>');}")
				.append("function frChatDraw(c){var h='';(c.Messages||[]).forEach(function(m){if(m.Role==='user')h+='<div class=\"chm u'+(m.Failed?' f':'')+'\">'+frEsc(m.Text)+'</div>'")
				.append("+(m.Failed?'<div class=\"msg\">Not answered: '+frEsc(m.Error||'failed')+'</div>':'');else h+='<div class=\"chm a\">'+frMd(m.Text)+'</div>'")
				.append("+'<div class=\"m\">'+frEsc(m.Model||'')+(m['Cost USD']?' &middot; about $'+frEsc(m['Cost USD']):'')+'</div>';});")
				.append("if(!(c.Messages||[]).length)h='<div class=\"m\">Ask your first question below.</div>';document.getElementById('frChat').innerHTML=h;")
				.append("document.getElementById('frChatWait').hidden=!c.Pending;var f=document.getElementById('frChatBox');")
				.append("if(!c.Open){f.hidden=true;document.getElementById('frChatErr').textContent='This chat is closed - start a new one from the plant page.';}")
				.append("[].forEach.call(f.querySelectorAll('textarea,button'),function(e){e.disabled=!!c.Pending});if(c.Pending)setTimeout(frChatLoad,3000);}")
				.append("function frChatLoad(){fetch('json').then(function(r){return r.json()}).then(function(c){var was=document.getElementById('frChatWait').hidden;frChatDraw(c);")
				.append("if(!c.Pending&&!was)window.scrollTo(0,document.body.scrollHeight);}).catch(function(){setTimeout(frChatLoad,5000)});}")
				.append("function frChatAsk(){var f=document.getElementById('frChatBox'),q=f.q.value.trim(),e=document.getElementById('frChatErr');if(!q)return false;e.textContent='';")
				.append("fetch('/fieldchat/'+frCid,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({Text:q})}).then(function(r){return r.json()})")
				.append(".then(function(j){if(j.Status!=='Thinking'){e.textContent=j.Reason||j.Status;return;}f.q.value='';frChatLoad();}).catch(function(){e.textContent='Could not reach Annabelle.'});return false;}")
				.append("document.addEventListener('DOMContentLoaded',frChatLoad);</script>");
		return page("Chat - " + chat.optString("Plant"), sb.toString());
	}

	// Analysis (2026-11-27): paste the Anthropic API key, pick model and effort, on/off - a setAnalysis action. The
	// key never comes back to the page: only whether one is saved and its last 4 characters.
	// The Analysis page's "Request log" (2026-12-02): FieldPackets/analysis-log.jsonl (FieldRecordAnalyzer.LOG_FILE -
	// named here, not referenced, so this page doesn't load the Anthropic SDK), newest first, the last LOG_PAGE_MAX.
	private static final int LOG_PAGE_MAX = 200;
	// The Analysis pages' pills (2026-12-04): Request Log first (the Home page's cog and AI banner open it), then
	// Configuration (Claude on/off, model, effort, key, credits).
	private static String analysisPills(boolean log) {
		return "<div class=\"tbb\" style=\"margin:4px 0 12px\"><a href=\"/fieldrecords/analysis/log\"" + (log ? " class=\"on\"" : "") + ">Request Log</a>"
				+ "<a href=\"/fieldrecords/analysis\"" + (log ? "" : " class=\"on\"") + ">Configuration</a></div>";
	}

	private String analysisLogPage() throws IOException {
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav><h1>Analysis</h1>" + analysisPills(true));
		File f = new File(settings.root, "analysis-log.jsonl");
		List<String> lines = f.isFile() ? Files.readAllLines(f.toPath(), StandardCharsets.UTF_8) : new java.util.ArrayList<String>();
		if (lines.isEmpty()) {
			sb.append("<p class=\"m\">No requests yet. Requests made before the log existed (2026-12-02) are not in it; their answers are on each plant's page.</p>");
			return page("Request log", sb.toString());
		}
		int ok = 0, failed = 0;
		java.math.BigDecimal total = java.math.BigDecimal.ZERO;
		for (String l : lines) {
			try {
				JSONObject j = new JSONObject(l);
				if (j.optBoolean("Ok")) ok++; else failed++;
				total = total.add(new java.math.BigDecimal(j.optString("Cost USD", "0").isEmpty() ? "0" : j.optString("Cost USD", "0")));
			} catch (Exception e) {
				// a torn line - skip it
			}
		}
		sb.append("<div class=\"m\">").append(lines.size()).append(" requests: ").append(ok).append(" answered, ").append(failed)
				.append(" failed &middot; about $").append(total.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString())
				.append(lines.size() > LOG_PAGE_MAX ? " &middot; showing the last " + LOG_PAGE_MAX : "").append("</div>");
		for (int i = lines.size() - 1; i >= 0 && i >= lines.size() - LOG_PAGE_MAX; i--) {
			JSONObject j;
			try {
				j = new JSONObject(lines.get(i));
			} catch (Exception e) {
				continue;
			}
			boolean good = j.optBoolean("Ok");
			JSONObject u = j.optJSONObject("Usage");
			sb.append("<div class=\"card\"><h2><a href=\"/fieldrecords/").append(enc(j.optString("Record Id"))).append("/\">")
					.append(esc(j.optString("Plant"))).append("</a> <span class=\"").append(good ? "m" : "msg").append("\">")
					.append(good ? esc(j.optString("Stop Reason")) : "failed").append("</span></h2>")
					.append("<div class=\"m\">").append(esc(j.optString("At"))).append(" &middot; ")
					.append(esc(j.optString("Model", j.optString("Model Asked")))).append(", effort ").append(esc(j.optString("Effort")))
					.append(" &middot; ").append(j.optInt("Photos Sent")).append(" photo(s) &middot; ").append(j.optDouble("Seconds", 0)).append(" s");
			if (u != null) {
				sb.append(" &middot; ").append(u.optLong("Input Tokens")).append(" in / ").append(u.optLong("Output Tokens")).append(" out tokens");
			}
			if (!j.optString("Cost USD").isEmpty()) sb.append(" &middot; about $").append(esc(j.optString("Cost USD")));
			sb.append("</div><div class=\"m\">Visit ").append(esc(j.optString("Visit Time"))).append(", packet ").append(esc(j.optString("Packet Id"))).append("</div>");
			if (!good) sb.append("<div class=\"msg\">").append(esc(j.optString("Error"))).append("</div>");
			sb.append("<details><summary>Prompt</summary><div class=\"an\">").append(esc(j.optString("Prompt"))).append("</div></details>");
			if (good) sb.append("<details><summary>Answer</summary><div class=\"an\">").append(esc(j.optString("Answer"))).append("</div></details>");
			sb.append("</div>");
		}
		return page("Request log", sb.toString());
	}

	// The title, and on the right the "Digital Stables (x)" button (2026-12-03): x, when there is any, is how many items
	// devices.digitalstables.com does not have yet. here / hereName: this page (under /fieldrecords/) and its name, so the
	// Digital Stables page can lead back to it ("Orangerie > Digital Stables"). Inputs has its own pill on the Home page.
	private static String titleBar(String titleHtml, String here, String hereName) {
		JSONObject st = com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.status();
		int toGo = st.has("Error") ? 0 : Math.max(0, st.optInt("Items") - st.optInt("Up To Date"));
		String href = "/fieldrecords/digitalstables/?from=" + enc(here) + "&t=" + enc(hereName);
		return "<div class=\"tb\"><h1>" + titleHtml + "</h1><div class=\"tbb\">"
				+ "<a href=\"" + esc(href) + "\" title=\"What devices.digitalstables.com has of these records\">Digital Stables" + (toGo > 0 ? " (" + toGo + ")" : "") + "</a>"
				+ "</div></div>";
	}

	// The page the Digital Stables page came from: {path under /fieldrecords/, its name}, from ?from=..&t=.. (only paths
	// of these pages; anything else leads back to Field Records).
	private static String[] cameFrom(String query) {
		String from = "", name = "Field Records";
		for (String kv : (query == null ? "" : query).split("&")) {
			int eq = kv.indexOf('=');
			if (eq < 0) continue;
			String v;
			try {
				v = java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
			} catch (Exception e) {
				continue;
			}
			if (kv.startsWith("from=") && v.matches("[A-Za-z0-9 _.'/-]{0,200}") && !v.contains("..") && !v.startsWith("/")) from = v;
			if (kv.startsWith("t=") && !v.trim().isEmpty() && v.length() <= 120) name = v.trim();
		}
		if (from.isEmpty()) name = "Field Records";
		return new String[] { from, name };
	}

	// What devices.digitalstables.com has (FieldRecordsSync, 2026-12-02; its own page since 2026-12-03): everything, then
	// area by area and the inputs, each with Send again.
	private String digitalStablesPage(String query) throws IOException {
		String[] back = cameFrom(query);
		String q = query == null ? "" : "?" + query;
		String backHref = "/fieldrecords/" + back[0].replace(" ", "%20");
		StringBuilder sb = new StringBuilder("<div class=\"tb\"><h1><a href=\"" + esc(backHref) + "\">" + esc(back[1]) + "</a> &rsaquo; Digital Stables</h1></div>");
		sb.append("<p class=\"m\">The farm's page on devices.digitalstables.com shows these records read-only. A few items go each time Annabelle "
				+ "publishes to Digital Stables (photos are big, so fewer at a time); this page shows what has arrived there.</p>");
		JSONObject all = com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.status();
		if (all.has("Error")) return page("Digital Stables", sb.append("<p class=\"msg\">").append(esc(all.optString("Error"))).append("</p>").toString());
		int items = all.optInt("Items"), there = all.optInt("Up To Date");
		sb.append("<div class=\"card\"><h2>").append(there == items ? "&#10003; All there" : "Sending: " + there + " of " + items + " there").append("</h2>");
		if (there != items) sb.append("<div>").append(toGo(all)).append("</div>");
		if (all.optLong("Acked At") > 0) sb.append("<div class=\"m\">Last confirmed by Digital Stables ").append(esc(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(all.optLong("Acked At"))))).append(".</div>");
		if (!all.optString("Refused").isEmpty()) sb.append("<div class=\"msg\">Refused: ").append(esc(all.optString("Refused"))).append("</div>");
		sb.append("</div>");
		sb.append("<table><tr><th>What</th><th>There</th><th></th></tr>");
		JSONArray areas = FieldSubjects.areas(settings);
		for (int i = 0; i < areas.length(); i++) row(sb, areas.getJSONObject(i).optString("Name"),
				com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.status(areas.getJSONObject(i).optString("Name")), areas.getJSONObject(i).optString("Name"), q);
		row(sb, "Not in an area", com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.status(""), "", q);
		row(sb, "Inputs", com.teleonome.framework.microcontroller.digitalstablespublisher.FieldRecordsSync.inputsStatus(), null, q);
		sb.append("</table>");
		sb.append("<form method=\"post\" action=\"/fieldrecords/digitalstables/").append(esc(q)).append("\" onsubmit=\"return confirm('Send every record, photo and input again?')\">")
				.append("<button class=\"sec\">Send everything again</button><span class=\"m\">only if the farm page is missing something</span></form>");
		return page("Digital Stables", sb.toString());
	}

	// one row of the Digital Stables page; area: the area to send again ("" = the ones in no area), null = no button
	private static void row(StringBuilder sb, String what, JSONObject st, String area, String q) {
		int items = st.optInt("Items"), there = st.optInt("Up To Date");
		if (items == 0 && area != null) return;
		sb.append("<tr><td>").append(esc(what)).append("</td><td>").append(there == items ? "&#10003; all " + items : there + " of " + items + " - " + toGo(st)).append("</td><td>");
		if (area != null && !area.isEmpty()) {
			sb.append("<form method=\"post\" action=\"/fieldrecords/digitalstables/").append(enc(area)).append(esc(q)).append("\" style=\"margin:0\"><button class=\"sec\">Send again</button></form>");
		}
		sb.append("</td></tr>");
	}

	private static String toGo(JSONObject st) {
		int v = st.optInt("Visits To Go"), ph = st.optInt("Photos To Go"), in = st.optInt("Inputs To Go");
		int rest = st.optInt("Items") - st.optInt("Up To Date") - v - ph - in;  // the index: the list of areas, plants and beds
		List<String> parts = new java.util.ArrayList<String>();
		if (rest > 0) parts.add("the list of plants");
		if (v > 0) parts.add(v + (v == 1 ? " visit" : " visits"));
		if (in > 0) parts.add(in + (in == 1 ? " input" : " inputs"));
		if (ph > 0) parts.add(ph + (ph == 1 ? " photo" : " photos"));
		return parts.isEmpty() ? "" : String.join(", ", parts) + " to go";
	}

	// ---------------------------------------------------------------- inputs (2026-12-03, FieldInputs)

	private String inputsPage() throws IOException {
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav>" + titleBar("Inputs", "inputs/", "Inputs")
				+ "<p class=\"m\">What goes on the plants and beds - fertilizers, Epsom salt, compost - shared by all of them. Take a photo of the bag: "
				+ "Claude reads the label, you check it and save it, and it can be chosen when fertilizing.</p>");
		sb.append("<div class=\"card\"><h2>+ Add input</h2>").append(CODE_BOX)
				.append("<form onsubmit=\"return frPhoto('','frBag','frAdd')\"><input type=\"file\" id=\"frBag\" accept=\"image/*\" capture=\"environment\">")
				.append("<button>Send the photo</button></form>")
				.append("<form onsubmit=\"return frAct({Action:'addInput'},'frAdd',frInputPage)\"><button class=\"sec\">Or fill one in by hand</button></form>")
				.append("<div id=\"frAdd\" class=\"msg\"></div></div>");
		List<JSONObject> inputs = FieldInputs.list(settings);
		if (inputs.isEmpty()) sb.append("<p class=\"m\">No inputs yet.</p>");
		sb.append("<div class=\"grid\">");
		for (JSONObject in : inputs) sb.append(inputCard(in));
		sb.append("</div>");
		return page("Inputs", sb.toString());
	}

	private static String inputCard(JSONObject in) {
		String id = in.optString("Input Id"), name = in.optString("Name");
		StringBuilder sb = new StringBuilder("<div class=\"card\">");
		JSONArray photos = in.optJSONArray("Photos");
		if (photos != null && photos.length() > 0) sb.append("<img class=\"thumb\" src=\"").append(enc(id)).append("/").append(enc(photos.getJSONObject(0).optString("File"))).append("\" alt=\"\">");
		sb.append("<h2><a href=\"").append(enc(id)).append("/\">").append(esc(name.isEmpty() ? "New input" : name)).append("</a></h2>");
		sb.append("<div class=\"m\">").append(esc(in.optString("Brand"))).append(in.optString("Brand").isEmpty() ? "" : " &middot; ").append(esc(in.optString("Kind")))
				.append(in.optString("NPK").isEmpty() ? "" : " &middot; NPK " + esc(in.optString("NPK"))).append("</div>");
		sb.append(stateTag(in.optString("State")));
		return sb.append("</div>").toString();
	}

	private static String stateTag(String state) {
		if (FieldInputs.STATE_READY.equals(state)) return "";
		String cls = FieldInputs.STATE_IDENTIFYING.equals(state) ? "wait" : "";
		String text = FieldInputs.STATE_IDENTIFYING.equals(state) ? "Claude is reading the label" : FieldInputs.STATE_FAILED.equals(state) ? "Could not be read" : "To check";
		return "<span class=\"tag " + cls + "\">" + text + "</span>";
	}

	private String inputPage(JSONObject in) throws IOException {
		String id = in.optString("Input Id"), state = in.optString("State"), name = in.optString("Name");
		String idJs = jsString(id);
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a> &rsaquo; <a href=\"/fieldrecords/inputs/\">Inputs</a></nav>");
		sb.append(titleBar(esc(name.isEmpty() ? "New input" : name) + " " + stateTag(state), "inputs/" + id + "/", name.isEmpty() ? "New input" : name));
		if (!in.optString("Brand").isEmpty() || !in.optString("Kind").isEmpty()) {
			sb.append("<p class=\"m\">").append(esc(in.optString("Brand"))).append(in.optString("Brand").isEmpty() ? "" : " &middot; ").append(esc(in.optString("Kind")))
					.append(in.optString("NPK").isEmpty() ? "" : " &middot; NPK " + esc(in.optString("NPK"))).append("</p>");
		}
		JSONArray photos = in.optJSONArray("Photos");
		if (photos != null && photos.length() > 0) {
			sb.append("<div class=\"ph\">");
			for (int i = 0; i < photos.length(); i++) {
				String f = photos.getJSONObject(i).optString("File");
				sb.append("<a href=\"").append(enc(f)).append("\" target=\"_blank\"><img src=\"").append(enc(f)).append("\" alt=\"\"></a>");
			}
			sb.append("</div>");
		}
		if (FieldInputs.STATE_IDENTIFYING.equals(state)) {
			sb.append("<div class=\"card\"><h2>Claude is reading the label</h2><div class=\"m\">It starts after the next Async Cycle and takes about a minute. "
					+ "This page reloads by itself.</div></div><script>setTimeout(function(){location.reload()},10000)</script>");
			return page(name.isEmpty() ? "New input" : name, sb.toString());
		}
		if (FieldInputs.STATE_FAILED.equals(state)) sb.append("<p class=\"msg\">").append(esc(in.optString("Error"))).append("</p>");
		JSONObject idf = in.optJSONObject("Identification");
		if (FieldInputs.STATE_TO_CHECK.equals(state)) {
			sb.append("<p>").append(idf == null ? "Fill it in, then Save." : "Check what Claude read, correct anything that is wrong, then Save.").append("</p>");
		}
		if (idf != null) {
			sb.append("<p class=\"m\">Read by ").append(esc(idf.optString("Model"))).append(" on ").append(esc(idf.optString("Created")))
					.append(idf.optString("Confidence").isEmpty() ? "" : ", sure: " + esc(idf.optString("Confidence")))
					.append(idf.optString("Cost USD").isEmpty() ? "" : ", about $" + esc(idf.optString("Cost USD"))).append(".")
					.append(idf.optString("Unreadable").isEmpty() ? "" : " Could not read: " + esc(idf.optString("Unreadable"))).append("</p>");
			JSONArray sources = idf.optJSONArray("Sources");
			if (sources != null && sources.length() > 0) {
				sb.append("<p class=\"m\">Looked up on the web").append(idf.optInt("Searches") > 0 ? " (" + idf.optInt("Searches") + (idf.optInt("Searches") == 1 ? " search)" : " searches)") : "").append(": ");
				for (int k = 0; k < sources.length(); k++) {
					String u = sources.optString(k);
					if (!u.matches("https?://\\S+")) continue;
					sb.append(k > 0 ? " &middot; " : "").append("<a href=\"").append(esc(u)).append("\" target=\"_blank\" rel=\"noopener\">").append(esc(u.replaceAll("^https?://(www\\.)?", "").replaceAll("/.*$", ""))).append("</a>");
				}
				sb.append("</p>");
			}
		}
		// the fields, to check and save (named f_..., so they never shadow a form's own properties)
		sb.append("<div class=\"card\"><h2>").append(FieldInputs.STATE_READY.equals(state) ? "Details" : "Check and save").append("</h2>").append(CODE_BOX)
				.append("<form onsubmit=\"return frAct({Action:'saveInput','Input Id':").append(idJs)
				.append(",Kind:this.f_kind.value,Name:this.f_name.value,Brand:this.f_brand.value,Form:this.f_form.value,Unit:this.f_unit.value,NPK:this.f_npk.value,")
				.append("Nutrients:this.f_nutrients.value,'Label Rate':this.f_rate.value,Description:this.f_description.value},'frIn')\" style=\"display:block\"><div class=\"fi\">");
		sb.append("<label>Name</label><input name=\"f_name\" maxlength=\"120\" required value=\"").append(esc(name)).append("\">");
		sb.append("<label>Brand</label><input name=\"f_brand\" maxlength=\"120\" value=\"").append(esc(in.optString("Brand"))).append("\">");
		sb.append("<label>Kind</label>").append(select("f_kind", FieldInputs.KINDS, in.optString("Kind")));
		sb.append("<label>Form</label>").append(select("f_form", FieldInputs.FORMS, in.optString("Form", "Solid")));
		sb.append("<label>Measured in</label>").append(select("f_unit", new String[] { "g", "ml" }, in.optString("Unit", "g")));
		sb.append("<label>NPK</label><input name=\"f_npk\" maxlength=\"40\" placeholder=\"e.g. 8-2-10\" value=\"").append(esc(in.optString("NPK"))).append("\">");
		sb.append("<label>Nutrients</label><textarea name=\"f_nutrients\" rows=\"4\" maxlength=\"1500\">").append(esc(in.optString("Nutrients"))).append("</textarea>");
		sb.append("<label>Label rate</label><textarea name=\"f_rate\" rows=\"3\" maxlength=\"1500\">").append(esc(in.optString("Label Rate"))).append("</textarea>");
		sb.append("<label>Description</label><textarea name=\"f_description\" rows=\"7\" maxlength=\"4000\">").append(esc(in.optString("Description"))).append("</textarea>");
		sb.append("</div><button>Save</button> <span id=\"frIn\" class=\"msg\"></span></form></div>");
		// more photos, read again, delete
		sb.append("<div class=\"card\"><h2>Photos</h2><div class=\"m\">Another photo - the back of the bag, where the analysis and the rates are - and Claude reads them all again.</div>")
				.append("<form onsubmit=\"return frPhoto(").append(idJs).append(",'frMore','frPh')\"><input type=\"file\" id=\"frMore\" accept=\"image/*\" capture=\"environment\">")
				.append("<button>Add the photo</button></form>");
		if (photos != null && photos.length() > 0) {
			sb.append("<form onsubmit=\"return confirm('Claude reads the label again and its answer replaces these details. Go on?') && frAct({Action:'identifyInput','Input Id':")
					.append(idJs).append("},'frPh')\"><button class=\"sec\">Identify again</button></form>");
		}
		sb.append("<div id=\"frPh\" class=\"msg\"></div></div>");
		sb.append("<div class=\"card\"><form onsubmit=\"return confirm('Delete this input? It is kept in inputs-deleted/.') && frAct({Action:'deleteInput','Input Id':")
				.append(idJs).append("},'frDel',function(){return '/fieldrecords/inputs/'})\"><button class=\"sec\">Delete input</button></form><div id=\"frDel\" class=\"msg\"></div></div>");
		return page(name.isEmpty() ? "New input" : name, sb.toString());
	}

	private static String select(String name, String[] options, String selected) {
		StringBuilder sb = new StringBuilder("<select name=\"").append(name).append("\">");
		for (String o : options) sb.append("<option").append(o.equals(selected) ? " selected" : "").append(">").append(esc(o)).append("</option>");
		return sb.append("</select>").toString();
	}

	private String analysisPage() throws IOException {
		java.util.Properties p = new java.util.Properties();
		File pf = new File(settings.root, "analysis.properties");
		if (pf.isFile()) {
			try (java.io.InputStream in = new java.io.FileInputStream(pf)) {
				p.load(in);
			}
		}
		boolean on = "claude".equalsIgnoreCase(p.getProperty("provider", "none").trim());
		String model = p.getProperty("model", FieldRecordActions.MODELS[0]).trim(), effort = p.getProperty("effort", "high").trim();
		File keyFile = new File(p.getProperty("apiKeyFile", FieldRecordActions.keyFile(settings).getAbsolutePath()).trim());
		String keyText = "none saved";
		if (keyFile.isFile()) {
			String k = new String(Files.readAllBytes(keyFile.toPath()), StandardCharsets.UTF_8).trim();
			keyText = "saved, ends in &hellip;" + esc(k.length() > 4 ? k.substring(k.length() - 4) : "");
		}
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav><h1>Analysis</h1>" + analysisPills(false));
		sb.append("<div class=\"card\"><h2>Now</h2><div>Analysis is <strong>").append(on ? "on" : "off").append("</strong>")
				.append(on ? " &middot; " + esc(model) + ", effort " + esc(effort) : "").append("</div><div class=\"m\">API key: ").append(keyText).append("</div>");
		File st = new File(settings.root, "analysis-status.json");
		if (st.isFile()) {
			JSONObject j = read(st);
			sb.append("<div class=\"").append(j.optBoolean("Ok") ? "m" : "msg").append("\">Last: ").append(esc(j.optString("Text"))).append(" (").append(esc(j.optString("At"))).append(")</div>");
		}
		sb.append("<div class=\"m\">Each filed visit that has no analysis yet is sent to Claude after an Async Cycle: its photos (up to 6), readings, note and the plant's earlier visits.</div>");
		sb.append("<div><a href=\"/fieldrecords/analysis/log\">Request log</a> <span class=\"m\">- every request to Claude: what was asked, the answer, tokens, cost, errors</span></div></div>");
		// the estimated balance (AnalysisSpend)
		JSONObject spend = AnalysisSpend.read(settings);
		java.math.BigDecimal credits = AnalysisSpend.credits(spend), left = AnalysisSpend.balance(spend);
		sb.append("<div class=\"card\"><h2>Credits</h2>");
		if (spend.getJSONArray("Credits").length() == 0) {
			sb.append("<div class=\"m\">No credits entered yet. Add what you bought in the Console (Settings &rarr; Billing), and the page keeps an estimate of what is left.</div>");
		} else {
			sb.append("<div style=\"font-size:28px;font-weight:700\"").append(left.signum() <= 0 ? " class=\"msg\"" : "").append(">about $").append(left.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append(" left</div>")
					.append("<div class=\"m\">$").append(credits.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append(" in credits &minus; $")
					.append(new java.math.BigDecimal(spend.optString("Spent", "0")).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append(" spent on ")
					.append(spend.optInt("Analyses")).append(spend.optInt("Analyses") == 1 ? " analysis" : " analyses")
					.append(spend.has("Since") ? " since " + esc(spend.optString("Since")) : "").append("</div>");
			JSONArray recent = spend.getJSONArray("Recent");
			if (recent.length() > 0) {
				sb.append("<table><tr><th>Analysis</th><th>Model</th><th>Cost</th></tr>");
				for (int i = recent.length() - 1; i >= Math.max(0, recent.length() - 10); i--) {
					JSONObject r = recent.getJSONObject(i);
					sb.append("<tr><td>").append(esc(r.optString("At"))).append(" &middot; ").append(esc(r.optString("What"))).append("</td><td>").append(esc(r.optString("Model")))
							.append("</td><td>$").append(esc(r.optString("Cost"))).append("</td></tr>");
				}
				sb.append("</table>");
			}
		}
		sb.append(CODE_BOX)
				.append("<form onsubmit=\"return frAct({Action:'addCredit',Amount:this.a.value,Note:this.n.value},'frCredit')\">$<input name=\"a\" inputmode=\"decimal\" size=\"7\" placeholder=\"10.00\" required>")
				.append("<input name=\"n\" placeholder=\"note (optional)\" maxlength=\"60\"><button>Add credits</button></form>")
				.append("<form onsubmit=\"return frAct({Action:'setBalance',Amount:this.a.value},'frCredit')\">$<input name=\"a\" inputmode=\"decimal\" size=\"7\" required>")
				.append("<button class=\"sec\">Set to the Console's balance</button></form><div id=\"frCredit\" class=\"msg\"></div>")
				.append("<div class=\"m\">An estimate: what each analysis cost (from the tokens the API reports and the list prices) taken off what you entered. It only knows what Annabelle spends with this key - the Console shows the real balance.</div></div>");
		sb.append("<div class=\"card\"><h2>Change</h2>").append(CODE_BOX)
				.append("<form onsubmit=\"return frAct({Action:'setAnalysis',Key:this.k.value,Model:this.m.value,Effort:this.e.value,Enabled:this.o.checked},'frAnalysis')\">")
				.append("<input name=\"k\" type=\"password\" autocomplete=\"off\" placeholder=\"").append(keyFile.isFile() ? "Paste a new key, or leave empty to keep it" : "Paste your Anthropic API key (sk-ant-...)").append("\" style=\"flex:1 1 260px\">")
				.append("<select name=\"m\">");
		for (String m : FieldRecordActions.MODELS) sb.append("<option").append(m.equals(model) ? " selected" : "").append(">").append(m).append("</option>");
		sb.append("</select><select name=\"e\">");
		for (String e : FieldRecordActions.EFFORTS) sb.append("<option").append(e.equals(effort) ? " selected" : "").append(">").append(e).append("</option>");
		sb.append("</select><label class=\"m\"><input name=\"o\" type=\"checkbox\"").append(on || !keyFile.isFile() ? " checked" : "").append("> on</label>")
				.append("<button>Save</button></form><div id=\"frAnalysis\" class=\"msg\"></div>")
				.append("<div class=\"m\">The key is saved on this Pi in /home/pi/Teleonome/secrets/anthropic.key, readable only by the Teleonome. It is never shown again, logged, or put in the denome.</div></div>");
		return page("Analysis", sb.toString());
	}

	private String subjectsJson() throws IOException {
		JSONArray areas = new JSONArray();
		JSONArray a = IrrigationSchedule.areas(settings);
		for (int i = 0; i < a.length(); i++) areas.put(a.getJSONObject(i).optString("Name"));
		JSONArray subjects = new JSONArray();
		for (JSONObject r : FieldSubjects.subjects(settings)) {
			JSONArray visits = r.optJSONArray("Visits");
			int n = visits == null ? 0 : visits.length();
			JSONObject x = new JSONObject().put("Record Id", r.optString("Record Id")).put("Name", r.optString("Plant"))
					.put("Type", r.optString("Record Type", FieldSubjects.TYPE_PLANT)).put("Area", r.optString("Area"))
					.put("Visits", n).put("Last Visit", n > 0 ? visits.getJSONObject(n - 1).optString("Visit Time") : "");
			// for Paula's Care Round (2026-12-04): size, Claude's advice, and the last watering and feed
			x.put("Size", r.optString("Size"));
			JSONObject rec = recommendation(r);
			if (rec != null) x.put("Recommendation", rec);
			JSONArray care = r.optJSONArray("Care");
			for (int i = 0; care != null && i < care.length(); i++) {
				JSONObject c = care.getJSONObject(i);
				String key = "Last " + c.optString("Kind");  // Last Irrigated, Last Fertilized: the latest Time (a round can be entered a day late)
				if (x.has(key) && x.getJSONObject(key).optString("Time").compareTo(c.optString("Time")) > 0) continue;
				JSONObject last = new JSONObject().put("Time", c.optString("Time"));
				if (c.has("Litres")) last.put("Litres", c.optDouble("Litres"));
				if (c.has("Inputs")) last.put("Inputs", c.getJSONArray("Inputs"));
				x.put(key, last);
			}
			subjects.put(x);
		}
		// the fertilizers a care entry can name (as careDialog offers them), for Paula's Care Round
		JSONArray inputs = new JSONArray();
		for (JSONObject in : FieldInputs.list(settings)) {
			String st = in.optString("State");
			if (st.equals("Identifying") || st.equals("Failed") || in.optString("Name").isEmpty()) continue;
			String unit = in.optString("Unit");
			if (!java.util.Arrays.asList(FieldSubjects.UNITS).contains(unit)) unit = "Liquid".equals(in.optString("Form")) ? "ml" : "g";
			inputs.put(new JSONObject().put("Input Id", in.optString("Input Id")).put("Name", in.optString("Name")).put("Brand", in.optString("Brand"))
					.put("Kind", in.optString("Kind")).put("Unit", unit).put("Label Rate", in.optString("Label Rate")));
		}
		// Arrivals: how many visits wait to be filed (the Home page's "Arrivals (n)" pill, 2026-12-03)
		// each area's care colour, for its pill on the Home page (2026-12-18): {"<area>": FieldSubjects.areaCare}
		JSONObject care = new JSONObject();
		List<JSONObject> all = FieldSubjects.subjects(settings);
		JSONObject day = FieldSubjects.dayTemperature(settings), rainDays = FieldSubjects.rainDays(settings);
		for (int i = 0; i < a.length(); i++) care.put(a.getJSONObject(i).optString("Name"), FieldSubjects.areaCare(a.getJSONObject(i), all, day, rainDays));
		return new JSONObject().put("Areas", areas).put("Subjects", subjects).put("Inputs", inputs).put("Arrivals", FieldSubjects.arrivals(settings).size())
				.put("Area Care", care).toString();
	}

	// ---------------------------------------------------------------- area calendar (2026-12-18)

	// "Plants" and "Calendar" under the area's title (2026-12-18, Ari: another layer of pills inside the area)
	private static String areaPills(String area, boolean calendar) {
		String base = "/fieldrecords/area/" + enc(area) + "/";
		return "<div class=\"tbb\" style=\"margin:4px 0 12px\"><a href=\"" + base + "\"" + (calendar ? "" : " class=\"on\"") + ">Plants</a>"
				+ "<a href=\"" + base + "calendar\"" + (calendar ? " class=\"on\"" : "") + ">Calendar</a></div>";
	}

	// The area's month: on each day, what was done (solid: the care entries of its plants and beds) and what is to be
	// done (dashed: from today on). To do: "Irrigate every N days" - the day after N days from the plant or bed that
	// waited longest, then every N days (assuming each is done on its day); late (red, on today) when that day has
	// passed, or one never had it. "Fertilize every N days" the same. "Irrigate when >= X C": each day from today whose
	// forecast high reaches X (the forecast covers about 5 days), unless it is today and every plant had it already.
	private String calendarPage(String area, String query) throws IOException {
		if (!FieldSubjects.areaExists(settings, area)) return areaPage(area);
		java.time.LocalDate today = java.time.LocalDate.now();
		java.time.YearMonth month = java.time.YearMonth.from(today);
		String m = query == null ? "" : query.replaceAll("^.*\\bm=([0-9]{4}-[0-9]{2}).*$", "$1");
		if (m.matches("[0-9]{4}-[0-9]{2}")) {
			try {
				month = java.time.YearMonth.parse(m);
			} catch (Exception e) {
				// this month
			}
		}
		JSONObject areaJson = new JSONObject();
		JSONArray all = IrrigationSchedule.areas(settings);
		for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).optString("Name").equals(area)) areaJson = all.getJSONObject(i);
		JSONObject scheduled = areaJson.optJSONObject("Accepted Days");   // the irrigation schedule in force (2026-12-27), or null
		List<JSONObject> here = new ArrayList<JSONObject>();
		for (JSONObject r : FieldSubjects.subjects(settings)) if (area.equals(r.optString("Area"))) here.add(r);
		// rain (2026-12-20): shown on every day that had some; when the area counts it, enough of it is an irrigation
		JSONObject rainDays = FieldSubjects.rainDays(settings);
		java.time.LocalDate rain = FieldSubjects.lastRainDay(areaJson, rainDays);
		boolean rainCounts = FieldSubjects.rainCounts(areaJson);
		double rainLeast = FieldSubjects.rainAtLeast(areaJson);

		// done: day -> kind -> {"n", "litres", "who": [..], "what": set of fertilizers}
		java.util.Map<String, java.util.Map<String, JSONObject>> done = new java.util.HashMap<String, java.util.Map<String, JSONObject>>();
		for (JSONObject r : here) {
			JSONArray care = r.optJSONArray("Care");
			java.util.Set<String> counted = new java.util.HashSet<String>();
			for (int i = 0; care != null && i < care.length(); i++) {
				JSONObject c = care.getJSONObject(i);
				String t = c.optString("Time"), kind = c.optString("Kind");
				if (t.length() < 10) continue;
				String day = t.substring(0, 10);
				JSONObject x = done.computeIfAbsent(day, k -> new java.util.HashMap<String, JSONObject>()).computeIfAbsent(kind, k -> new JSONObject().put("n", 0).put("litres", 0.0).put("who", new JSONArray()).put("what", new JSONArray()));
				if (counted.add(day + kind)) x.put("n", x.optInt("n") + 1).getJSONArray("who").put(r.optString("Plant"));
				if (c.has("Litres")) x.put("litres", x.optDouble("litres") + c.optDouble("Litres"));
				JSONArray in = c.optJSONArray("Inputs");
				for (int j = 0; in != null && j < in.length(); j++) {
					String name = in.getJSONObject(j).optString("Name", in.getJSONObject(j).optString("Input Id"));
					boolean have = false;
					for (int k = 0; k < x.getJSONArray("what").length(); k++) if (x.getJSONArray("what").optString(k).equals(name)) have = true;
					if (!have) x.getJSONArray("what").put(name);
				}
			}
		}

		// to do: day -> chips; "next" lines for under the month
		java.util.Map<String, List<String>> todo = new java.util.HashMap<String, List<String>>();
		List<String> next = new ArrayList<String>();
		String[][] kinds = { { "Irrigated", "Irrigate Every Days", "irr", "Irrigate", "irrigation" }, { "Fertilized", "Fertilize Every Days", "fer", "Fertilize", "feed" } };
		java.time.LocalDate last = month.atEndOfMonth();
		java.util.Set<String> irrigateDays = new java.util.HashSet<String>();
		for (String[] k : kinds) {
			int every = areaJson.optInt(k[1], 0);
			if (scheduled != null && k[2].equals("irr") && !here.isEmpty()) {   // the accepted schedule's days, instead of the rules
				java.time.LocalDate late = null;
				boolean waiting = false;
				for (JSONObject r : here) {
					java.time.LocalDate due = IrrigationSchedule.due(scheduled, r);
					if (due == null) continue;
					waiting = true;
					if (due.isBefore(today) && (late == null || due.isBefore(late))) late = due;
				}
				if (late != null) addTodo(todo, today, "<span class=\"ch todo irr late\" title=\"Irrigate - late: scheduled for " + dayName(late, today) + "\">" + ICON_DROP + "<span class=\"t\">Irrigate late</span></span>");
				for (String day : new java.util.TreeSet<String>(scheduled.keySet())) {
					java.time.LocalDate d = java.time.LocalDate.parse(day);
					if (d.isBefore(today) || (d.equals(today) && !waiting)) continue;
					addTodo(todo, d, "<span class=\"ch todo irr\" title=\"Irrigate " + litres(scheduled.getJSONObject(day).optDouble("Litres")) + " L each (accepted schedule)\">" + ICON_DROP + "<span class=\"t\">Irrigate</span></span>");
				}
				java.time.LocalDate following = IrrigationSchedule.next(scheduled, waiting ? today : today.plusDays(1));
				next.add((late != null ? "<b>Irrigate now</b> - late (scheduled for " + dayName(late, today) + "); next" : "Next") + " irrigation: <b>" + (following == null ? "none scheduled" : dayName(following, today)) + "</b> (accepted schedule)");
				continue;
			}
			if (every <= 0 || here.isEmpty()) continue;
			long worst = -1;
			boolean never = false;
			for (JSONObject r : here) {
				long d = FieldSubjects.daysSince(r, k[0], rain);
				if (d < 0) never = true;
				else worst = Math.max(worst, d);
			}
			java.time.LocalDate due = never ? today : today.minusDays(worst).plusDays(every);
			java.time.LocalDate first = due;
			if (due.isBefore(today) || never) {
				String why = never ? "a plant never had it" : "due " + due.getDayOfMonth() + " " + due.getMonth().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH);
				addTodo(todo, today, "<span class=\"ch todo " + k[2] + " late\" title=\"" + k[3] + " - late: " + esc(why) + "\">" + (k[2].equals("irr") ? ICON_DROP : ICON_SPROUT) + "<span class=\"t\">" + k[3] + " late</span></span>");
				if (k[2].equals("irr")) irrigateDays.add(today.toString());
				next.add("<b>" + k[3] + " now</b> - late (" + esc(why) + ")");
				first = today.plusDays(every);
			} else {
				next.add("Next " + k[4] + ": <b>" + dayName(due, today) + "</b> (every " + every + " days)");
			}
			for (java.time.LocalDate d = first; !d.isAfter(last); d = d.plusDays(every)) {
				if (d.isBefore(today)) continue;
				addTodo(todo, d, "<span class=\"ch todo " + k[2] + "\" title=\"" + k[3] + " (every " + every + " days)\">" + (k[2].equals("irr") ? ICON_DROP : ICON_SPROUT) + "<span class=\"t\">" + k[3] + "</span></span>");
				if (k[2].equals("irr")) irrigateDays.add(d.toString());
			}
		}
		JSONObject forecast = FieldSubjects.forecastDays(settings);
		double hot = areaJson.optDouble("Irrigate At Temperature", Double.NaN);
		if (scheduled == null && !Double.isNaN(hot) && !here.isEmpty()) {
			boolean allToday = true;
			for (JSONObject r : here) if (FieldSubjects.daysSince(r, "Irrigated", rain) != 0) allToday = false;
			List<String> hotDays = new ArrayList<String>();
			for (String day : new java.util.TreeSet<String>(forecast.keySet())) {
				if (forecast.optDouble(day) < hot || (day.equals(today.toString()) && allToday)) continue;
				hotDays.add(dayName(java.time.LocalDate.parse(day), today) + " " + deg(forecast.optDouble(day)) + "&deg;");
				if (irrigateDays.contains(day)) continue;   // already an Irrigate that day
				addTodo(todo, java.time.LocalDate.parse(day), "<span class=\"ch todo irr" + (day.equals(today.toString()) ? " late" : "") + "\" title=\"Hot day: " + deg(forecast.optDouble(day))
						+ " C forecast, irrigate when &ge; " + deg(hot) + "\">" + ICON_DROP + "<span class=\"t\">Irrigate (hot)</span></span>");
			}
			if (!hotDays.isEmpty()) next.add("Hot days (&ge; " + deg(hot) + "&deg;C): " + String.join(", ", hotDays));
		}

		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav>").append(titleBar(esc(area), "area/" + area + "/calendar", area)).append(areaPills(area, true));
		if (areaJson.optInt("Irrigate Every Days", 0) <= 0 && areaJson.optInt("Fertilize Every Days", 0) <= 0 && Double.isNaN(hot) && scheduled == null) {
			sb.append("<p class=\"m\">No care settings for this area yet, so the calendar shows only what was done. Set how often in <a href=\"/fieldrecords/settings/\">Area settings</a>.</p>");
		}
		if (rainCounts) next.add("Rain of " + FieldSubjects.mm(rainLeast) + " mm or more in a day counts as irrigation here"
				+ (rain == null ? "" : " - last " + dayName(rain, today) + ", " + FieldSubjects.mm(FieldSubjects.rainOn(rainDays, rain.toString())) + " mm"));
		if (!next.isEmpty()) sb.append("<div class=\"card\">").append(String.join("<br>", next)).append("</div>");
		String base = "/fieldrecords/area/" + enc(area) + "/calendar?m=";
		sb.append("<div class=\"calh\"><a href=\"").append(base).append(month.minusMonths(1)).append("\" title=\"Month before\">&lsaquo;</a><h2>")
				.append(month.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)).append(" ").append(month.getYear()).append("</h2><a href=\"")
				.append(base).append(month.plusMonths(1)).append("\" title=\"Month after\">&rsaquo;</a>")
				.append(month.equals(java.time.YearMonth.from(today)) ? "" : "<a href=\"" + base + java.time.YearMonth.from(today) + "\" style=\"font-size:14px\">Today</a>").append("</div>");
		sb.append("<div class=\"leg\"><span class=\"ch done irr\">").append(ICON_DROP).append("Irrigated</span><span class=\"ch done fer\">").append(ICON_SPROUT).append("Fertilized</span>")
				.append("<span class=\"m\">done</span><span class=\"ch todo irr\">").append(ICON_DROP).append("Irrigate</span><span class=\"ch todo fer\">").append(ICON_SPROUT)
				.append("Fertilize</span><span class=\"m\">to do</span><span class=\"ch todo irr late\">").append(ICON_DROP).append("late</span>")
				.append("<span class=\"ch rain").append(rainCounts ? " counts" : "").append("\">").append(ICON_RAIN).append("rain</span>")
				.append(rainCounts ? "<span class=\"m\">(solid blue: enough to count as irrigation)</span>" : "").append("</div>");
		sb.append("<div class=\"cal\">");
		for (String dn : new String[] { "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun" }) sb.append("<div class=\"dn\">").append(dn).append("</div>");
		java.time.LocalDate start = month.atDay(1);
		start = start.minusDays(start.getDayOfWeek().getValue() - 1);
		for (java.time.LocalDate d = start; !d.isAfter(last) || d.getDayOfWeek() != java.time.DayOfWeek.MONDAY; d = d.plusDays(1)) {
			String day = d.toString();
			boolean in = java.time.YearMonth.from(d).equals(month);
			sb.append("<div class=\"d").append(in ? "" : " out").append(d.equals(today) ? " today" : d.isBefore(today) ? " past" : "").append("\"><div class=\"n\">").append(d.getDayOfMonth());
			if (forecast.has(day)) {
				double t = forecast.optDouble(day);
				sb.append("<span class=\"tmp").append(!Double.isNaN(hot) && t >= hot ? " hot" : "").append("\" title=\"forecast high\">").append(deg(Math.round(t))).append("&deg;</span>");
			}
			sb.append("</div>");
			double mmDay = FieldSubjects.rainOn(rainDays, day);
			if (mmDay > 0) {
				boolean counts = rainCounts && mmDay >= rainLeast && !d.isAfter(today);
				JSONObject rd = rainDays.optJSONObject(day);
				sb.append("<span class=\"ch rain").append(counts ? " counts" : "").append("\" title=\"Rain ").append(FieldSubjects.mm(mmDay)).append(" mm (")
						.append(esc(rd == null ? "" : rd.optString("Source"))).append(")").append(counts ? " - counts as irrigation" : rainCounts ? " - less than " + FieldSubjects.mm(rainLeast) + " mm, does not count" : "")
						.append("\">").append(ICON_RAIN).append("<span class=\"t\">").append(FieldSubjects.mm(mmDay)).append(" mm</span></span>");
			}
			java.util.Map<String, JSONObject> dd = done.get(day);
			for (String[] k : kinds) {
				JSONObject x = dd == null ? null : dd.get(k[0]);
				if (x == null) continue;
				int n = x.optInt("n");
				String count = n == here.size() && n > 1 ? "all " + n : n + (n == 1 ? " plant" : " plants");
				String detail = (x.optDouble("litres") > 0 ? litres(x.optDouble("litres")) + " L" : "")
						+ (x.getJSONArray("what").length() > 0 ? x.getJSONArray("what").join(", ").replace("\"", "") : "");
				sb.append("<span class=\"ch done ").append(k[2]).append("\" title=\"").append(esc(k[0] + ": " + x.getJSONArray("who").join(", ").replace("\"", "") + (detail.isEmpty() ? "" : " - " + detail)))
						.append("\">").append(k[2].equals("irr") ? ICON_DROP : ICON_SPROUT).append("<span class=\"t\">").append(count).append("</span></span>");
			}
			for (String chip : todo.getOrDefault(day, new ArrayList<String>())) sb.append(chip);
			sb.append("</div>");
		}
		sb.append("</div><p class=\"m\">Solid: done (hover for which plants, litres, fertilizer). Dashed: to do, from the area's settings and the forecast; ")
				.append("each next one is counted as if the one before is done on its day. The forecast covers about 5 days.</p>");
		return page(area + " - Calendar", sb.toString());
	}

	// ---------------------------------------------------------------- today (2026-12-19)

	// The Home page's "Today" pill: in every area, what is to be done today, by the same rules as the area calendar but
	// plant by plant - each plant or bed whose last irrigation (or feed) is N or more days ago, or that never had one,
	// and on a day whose forecast reaches the area's "Irrigate At Temperature", each one not irrigated yet today.
	// Late (red) when it is past its day. Under each area, what was already done today.
	private String todayPage() throws IOException {
		java.time.LocalDate today = java.time.LocalDate.now();
		JSONObject forecast = FieldSubjects.forecastDays(settings);
		double high = forecast.optDouble(today.toString(), Double.NaN);
		List<JSONObject> subjects = FieldSubjects.subjects(settings);
		JSONArray areas = IrrigationSchedule.areas(settings);
		JSONObject rainDays = FieldSubjects.rainDays(settings);
		String[][] kinds = { { "Irrigated", "Irrigate Every Days", "irr", "Irrigate" }, { "Fertilized", "Fertilize Every Days", "fer", "Fertilize" } };
		JSONObject plan = IrrigationSchedule.read(settings);   // Claude's schedule for the week (2026-12-27), when there is one
		StringBuilder cards = new StringBuilder();
		int tasks = 0, unset = 0;
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i);
			String name = a.optString("Name");
			List<JSONObject> here = new ArrayList<JSONObject>();
			for (JSONObject r : subjects) if (name.equals(r.optString("Area"))) here.add(r);
			here.sort((x, y) -> x.optString("Plant").compareToIgnoreCase(y.optString("Plant")));
			if (here.isEmpty()) continue;
			java.time.LocalDate rain = FieldSubjects.lastRainDay(a, rainDays);   // 2026-12-20: enough rain is an irrigation
			double hot = a.optDouble("Irrigate At Temperature", Double.NaN);
			JSONObject scheduled = a.optJSONObject("Accepted Days");   // the irrigation schedule in force, instead of the two irrigation rules
			if (a.optInt("Irrigate Every Days", 0) <= 0 && a.optInt("Fertilize Every Days", 0) <= 0 && Double.isNaN(hot) && scheduled == null) unset++;
			StringBuilder rows = new StringBuilder();
			java.util.Set<String> irrigating = new java.util.HashSet<String>();
			for (String[] k : kinds) {
				int every = a.optInt(k[1], 0);
				if (scheduled != null && k[2].equals("irr")) {
					List<String> due = new ArrayList<String>(), ids = new ArrayList<String>();
					java.time.LocalDate day = null;
					for (JSONObject r : here) {
						java.time.LocalDate d = IrrigationSchedule.due(scheduled, r);
						if (d == null) continue;
						day = d;   // the same one for every plant: the latest scheduled day up to today
						due.add(subjectLink(r));
						ids.add(r.optString("Record Id"));
					}
					if (due.isEmpty()) continue;
					tasks++;
					boolean late = day.isBefore(today);
					rows.append(todayRow("irr", "Irrigated", "Irrigate " + litres(scheduled.getJSONObject(day.toString()).optDouble("Litres")) + " L each" + (late ? ", late" : ""), late,
							"Accepted schedule: " + dayName(day, today), due, name, ids, here.size()));
					continue;
				}
				if (every <= 0) continue;
				List<String> due = new ArrayList<String>(), ids = new ArrayList<String>();
				boolean late = false;
				for (JSONObject r : here) {
					long d = FieldSubjects.daysSince(r, k[0], rain);
					if (d >= 0 && d < every) continue;
					if (d < 0 || d > every) late = true;
					due.add(subjectLink(r) + " <span class=\"m\">(" + (d < 0 ? "never" : d == 1 ? "1 day ago" : d + " days ago") + ")</span>");
					ids.add(r.optString("Record Id"));
					if (k[2].equals("irr")) irrigating.add(r.optString("Record Id"));
				}
				if (due.isEmpty()) continue;
				tasks++;
				rows.append(todayRow(k[2], k[0], k[3] + (late ? " late" : ""), late, k[3] + " every " + every + " days", due, name, ids, here.size()));
			}
			if (scheduled == null && !Double.isNaN(hot) && !Double.isNaN(high) && high >= hot) {
				List<String> due = new ArrayList<String>(), ids = new ArrayList<String>();
				for (JSONObject r : here) {
					if (FieldSubjects.daysSince(r, "Irrigated", rain) == 0 || irrigating.contains(r.optString("Record Id"))) continue;
					due.add(subjectLink(r));
					ids.add(r.optString("Record Id"));
				}
				if (!due.isEmpty()) {
					tasks++;
					rows.append(todayRow("irr", "Irrigated", "Irrigate (hot)", true, "Hot day: " + deg(high) + " &deg;C forecast, irrigate when &ge; " + deg(hot), due, name, ids, here.size()));
				}
			}
			List<String> doneToday = new ArrayList<String>();
			for (String[] k : kinds) {
				List<String> who = new ArrayList<String>();
				for (JSONObject r : here) if (FieldSubjects.daysSince(r, k[0]) == 0) who.add(esc(r.optString("Plant")));
				if (!who.isEmpty()) doneToday.add(k[0] + ": " + String.join(", ", who));
			}
			if (rain != null && rain.equals(today)) doneToday.add("Rain " + FieldSubjects.mm(FieldSubjects.rainOn(rainDays, today.toString())) + " mm: counts as irrigation of all " + here.size());
			if (rows.length() == 0 && doneToday.isEmpty()) continue;
			cards.append("<div class=\"card\"><h2><a href=\"/fieldrecords/area/").append(enc(name)).append("/\">").append(esc(name)).append("</a></h2>")
					.append(rows.length() == 0 ? "<div class=\"m\">Nothing left to do here today.</div>" : rows.toString())
					.append(scheduled != null ? planLine(plan.optJSONObject("Accepted"), "Accepted schedule:", name, today, today.plusDays(1))
							: rows.indexOf("frCareSome('Irrigated'") < 0 ? "" : planLine(plan.optJSONObject("Schedule"), "Claude's schedule (not accepted):", name, today, today))
					.append(doneToday.isEmpty() ? "" : "<div class=\"tdd\">Done today &middot; " + String.join(" &middot; ", doneToday) + "</div>").append("</div>");
		}
		String date = today.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " " + today.getDayOfMonth() + " "
				+ today.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH);
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav>").append(titleBar("Today", "today/", "Today"))
				.append("<p class=\"m\">").append(date).append(Double.isNaN(high) ? "" : " &middot; forecast high " + deg(Math.round(high)) + " &deg;C").append(" &middot; ")
				.append(tasks == 0 ? "nothing to do" : tasks == 1 ? "1 task" : tasks + " tasks").append("</p>");
		sb.append(rainCard(rainDays, today));
		sb.append(irrigationCard(plan, subjects, today));
		if (tasks == 0) sb.append("<div class=\"card\">Nothing needs irrigating or fertilizing today.</div>");
		sb.append(cards);
		if (tasks > 0) sb.append(careDialog());
		sb.append(rainDialog());
		if (unset > 0) sb.append("<p class=\"m\">").append(unset == 1 ? "1 area has" : unset + " areas have").append(" no care settings, so nothing is ever due there. Set how often in <a href=\"/fieldrecords/settings/\">Area settings</a>.</p>");
		return page("Today", sb.toString());
	}

	// The Today page's rain (2026-12-20): today's and yesterday's, the "Add Rainfall" button, and the last week's
	// entries - typed ones can be deleted; a day the rain gauge has a total uses it, and the typed ones only show.
	private String rainCard(JSONObject rainDays, java.time.LocalDate today) {
		JSONObject days = FieldSubjects.rainfall(settings).getJSONObject("Days");
		String t = today.toString(), y = today.minusDays(1).toString();
		JSONObject rt = rainDays.optJSONObject(t);
		StringBuilder sb = new StringBuilder("<div class=\"card\"><div style=\"display:flex;align-items:center;gap:10px;flex-wrap:wrap\"><span class=\"ch rain\" style=\"display:inline-flex;font-size:13px\">").append(ICON_RAIN)
				.append("<span class=\"t\">Rain today ").append(FieldSubjects.mm(FieldSubjects.rainOn(rainDays, t))).append(" mm").append(rt == null ? "" : " (" + esc(rt.optString("Source")) + ")")
				.append(" &middot; yesterday ").append(FieldSubjects.mm(FieldSubjects.rainOn(rainDays, y))).append(" mm</span></span>")
				.append("<button class=\"cbad rain\" style=\"margin-left:auto\" onclick=\"return frRain()\">").append(ICON_RAIN).append("Add Rainfall</button></div>");
		StringBuilder list = new StringBuilder();
		for (int i = 0; i < 7; i++) {
			String day = today.minusDays(i).toString();
			JSONObject d = days.optJSONObject(day);
			if (d == null) continue;
			boolean sensor = d.optJSONObject("Sensor") != null;
			String when = dayName(today.minusDays(i), today);
			if (sensor) list.append("<div class=\"rain-e\"><b>").append(when).append("</b> ").append(FieldSubjects.mm(d.getJSONObject("Sensor").optDouble("mm"))).append(" mm <span class=\"m\">")
					.append(esc(d.getJSONObject("Sensor").optString("Source"))).append(", ").append(esc(d.getJSONObject("Sensor").optString("Updated"))).append("</span></div>");
			JSONArray e = d.optJSONArray("Entries");
			for (int j = 0; e != null && j < e.length(); j++) {
				JSONObject x = e.getJSONObject(j);
				list.append("<div class=\"rain-e\"").append(sensor ? " style=\"opacity:.6\" title=\"the rain gauge's total is used this day\"" : "").append("><b>").append(when).append("</b> ")
						.append(FieldSubjects.mm(x.optDouble("mm"))).append(" mm <span class=\"m\">typed in").append(x.optString("Note").isEmpty() ? "" : " - " + esc(x.optString("Note")))
						.append(sensor ? " (not used: the gauge has this day)" : "").append("</span> <a href=\"#\" class=\"m\" onclick=\"return confirm('Delete this rain entry?') && frAct({Action:'deleteRainfall','Rain Id':")
						.append(jsString(x.optString("Rain Id"))).append("},'frRainList')\">delete</a></div>");
			}
		}
		if (list.length() > 0) sb.append("<div style=\"margin-top:8px\">").append(list).append("</div><div id=\"frRainList\" class=\"msg\"></div>");
		if (settings.rainSensor == null) sb.append("<div class=\"m\" style=\"margin-top:6px\">No rain gauge yet: rain is what you type in here.</div>");
		return sb.append("</div>").toString();
	}

	// The Today page's irrigation schedule (2026-12-27, IrrigationSchedule): the last one in short, the button that opens it
	// (scheduleDialog), a note for Claude, and "Generate Irrigation Schedule", which opens the new one when it is made.
	private String irrigationCard(JSONObject plan, List<JSONObject> subjects, java.time.LocalDate today) {
		boolean pending = IrrigationSchedule.pending();
		StringBuilder sb = new StringBuilder("<div class=\"card\"><h2>Irrigation schedule</h2>");
		JSONObject p = plan.optJSONObject("Schedule");
		if (p != null) {
			String old = IrrigationSchedule.outdated(p, FieldSubjects.rainfall(settings), subjects);
			sb.append("<div>").append(esc(p.optString("Summary"))).append("</div>");
			if (!old.isEmpty()) sb.append("<div class=\"msg\">This schedule may be out of date: ").append(old).append(". Generate it again.</div>");
			JSONObject accepted = plan.optJSONObject("Accepted");
			boolean inForce = accepted != null && !IrrigationSchedule.over(accepted), same = inForce && sameSchedule(p, accepted);
			if (!same) sb.append(scheduleTable(p, today));
			sb.append("<div class=\"m\">").append(scheduleState(p, accepted, today)).append("</div>");
			// the one in force, with his changes; its days can be clicked (2026-12-31)
			if (inForce) sb.append(same ? "" : "<div style=\"margin-top:8px\"><b>In force now</b></div>").append(scheduleTable(accepted, today, subjects))
					.append("<div class=\"m\">Click a blue day to cancel or modify it.</div>").append(dayDialog(accepted, today));
			sb.append("<div class=\"cb\"><button class=\"cbad rec\" onclick=\"document.getElementById('frPlanD').showModal();return false\">See the analysis and recommendation</button></div>");
		} else sb.append("<div class=\"m\">Claude looks at the soil readings, the rain, the waterings and the forecast, and says which days to irrigate each area and how much.</div>");
		if (!pending && !plan.optString("Error").isEmpty()) sb.append("<div class=\"msg\">The last request failed: ").append(esc(plan.optString("Error"))).append("</div>");
		sb.append("<form onsubmit=\"return frPlan(this)\"><textarea name=\"note\" rows=\"2\" maxlength=\"").append(IrrigationSchedule.MAX_NOTE_CHARS)
				.append("\" style=\"flex:1 1 100%;box-sizing:border-box\" placeholder=\"Anything Claude should know? e.g. the soil felt very moist yesterday, and it has been cold (optional)\"></textarea>")
				.append("<button id=\"frPlanB\" class=\"cbad irr\"").append(pending ? " disabled" : "").append(">").append(ICON_DROP).append("Generate Irrigation Schedule</button></form><div id=\"frPlanMsg\" class=\"msg\"></div>");
		sb.append("</div>");
		if (p != null) sb.append(scheduleDialog(p, plan.optJSONObject("Accepted"), today));
		if (pending) sb.append("<script>frPlanWait()</script>");
		return sb.toString();
	}

	// The popup: Claude's analysis, then the recommendation, then the button that accepts it.
	private static String scheduleDialog(JSONObject p, JSONObject accepted, java.time.LocalDate today) {
		StringBuilder sb = new StringBuilder("<dialog id=\"frPlanD\" style=\"max-width:720px;width:92vw;max-height:88vh;overflow:auto;box-sizing:border-box\">")
				.append("<div style=\"display:flex;justify-content:space-between;gap:10px;align-items:flex-start\"><h2>Irrigation schedule</h2>")
				.append("<button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Close</button></div>")
				.append("<div class=\"m\">Made ").append(esc(p.optString("Created"))).append(" by ").append(esc(p.optString("Model"))).append(", about $").append(esc(p.optString("Cost USD"))).append("</div>")
				.append("<h2 style=\"margin-top:14px\">Analysis</h2>");
		if (!p.optString("Analysis").isEmpty()) sb.append("<div class=\"note\">").append(esc(p.optString("Analysis"))).append("</div>");
		JSONArray dates = p.getJSONArray("Dates"), areas = p.getJSONArray("Areas"), cautions = p.optJSONArray("Cautions");
		StringBuilder days = new StringBuilder();
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i), on = a.getJSONObject("Days");
			String name = "<b>" + esc(a.optString("Area")) + "</b>";
			sb.append("<div style=\"margin:10px 0\">").append(name).append(" ").append(esc(a.optString("Why")));
			if (!a.optString("Check").isEmpty()) sb.append("<br><span class=\"m\">Check: ").append(esc(a.optString("Check"))).append("</span>");
			sb.append("</div>");
			days.append("<div style=\"margin:8px 0\">").append(name);
			if (on.length() == 0) days.append(": no irrigation these days");
			for (int j = 0; j < dates.length(); j++) {
				JSONObject d = on.optJSONObject(dates.getString(j));
				if (d != null) days.append("<br>&middot; ").append(dayName(java.time.LocalDate.parse(dates.getString(j)), today)).append(": ").append(litres(d.optDouble("Litres"))).append(" L each")
						.append(d.optString("Why").isEmpty() ? "" : " - " + esc(d.optString("Why")));
			}
			days.append("</div>");
		}
		for (int i = 0; cautions != null && i < cautions.length(); i++) sb.append("<div class=\"m\">&#9888; ").append(esc(cautions.getString(i))).append("</div>");
		sb.append("<details><summary class=\"m\">What Claude was given</summary><div class=\"note m\">").append(esc(p.optString("Context"))).append("</div></details>");
		return sb.append("<h2 style=\"margin-top:16px;padding-top:12px;border-top:1px solid var(--line)\">Recommendation</h2><div>").append(esc(p.optString("Summary"))).append("</div>")
				.append(scheduleTable(p, today)).append(days).append(acceptBox(p, accepted, today)).append("</dialog>")
				// opened by frPlanWait when this one has just been made
				.append("<script>try{if(sessionStorage.getItem('frPlanShow')){sessionStorage.removeItem('frPlanShow');document.getElementById('frPlanD').showModal()}}catch(e){}</script>").toString();
	}

	// a row per area, a column per day, the litres for each plant
	private static String scheduleTable(JSONObject p, java.time.LocalDate today) {
		return scheduleTable(p, today, null);
	}

	// subjects: for the schedule in force (2026-12-31) - a coming day, or the one its plants still wait for, opens
	// dayDialog, and so does a cancelled one; a day that was irrigated does not. null: nothing to click
	private static String scheduleTable(JSONObject p, java.time.LocalDate today, List<JSONObject> subjects) {
		JSONArray dates = p.getJSONArray("Dates"), areas = p.getJSONArray("Areas");
		StringBuilder sb = new StringBuilder("<table class=\"isc\"><tr><th>Litres each</th>");
		for (int i = 0; i < dates.length(); i++) {
			java.time.LocalDate d = java.time.LocalDate.parse(dates.getString(i));
			sb.append("<th").append(d.equals(today) ? " class=\"now\"" : "").append(">").append(d.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH))
					.append("<br><small>").append(d.getDayOfMonth()).append("/").append(d.getMonthValue()).append("</small></th>");
		}
		sb.append("</tr>");
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i);
			sb.append("<tr><td>").append(esc(a.optString("Area"))).append("</td>");
			JSONObject cancelled = subjects == null ? null : a.optJSONObject("Cancelled");
			java.time.LocalDate waiting = subjects == null ? null : IrrigationSchedule.waitingFor(IrrigationSchedule.acceptedDays(p, a.optString("Area")), subjects, a.optString("Area"));
			for (int j = 0; j < dates.length(); j++) {
				java.time.LocalDate date = java.time.LocalDate.parse(dates.getString(j));
				JSONObject d = a.getJSONObject("Days").optJSONObject(dates.getString(j)), off = d != null || cancelled == null ? null : cancelled.optJSONObject(dates.getString(j));
				if (d == null && off == null) {
					sb.append("<td>&ndash;</td>");
					continue;
				}
				JSONObject x = d != null ? d : off;
				String text = litres(x.optDouble("Litres")) + " L", note = d != null ? d.optString("Why") : off.optString("Note");
				if (off != null) text = "<s>" + text + "</s><small>cancelled</small>";
				boolean click = subjects != null && (off != null || date.isAfter(today) || date.equals(waiting));
				sb.append("<td class=\"").append(d != null ? "on" : "off").append("\"").append(note.isEmpty() ? "" : " title=\"" + esc(note) + "\"").append(">");
				if (click) sb.append("<button type=\"button\" onclick=\"return frDay(this)\" data-area=\"").append(esc(a.optString("Area"))).append("\" data-day=\"").append(date).append("\" data-when=\"")
						.append(dayName(date, today)).append("\" data-litres=\"").append(litres(x.optDouble("Litres"))).append("\" data-note=\"").append(esc(note)).append("\" data-off=\"").append(off != null ? "1" : "").append("\">");
				sb.append(text).append(click ? "</button>" : "").append("</td>");
			}
			sb.append("</tr>");
		}
		return sb.append("</table>").toString();
	}

	// The popup of one area's day in the schedule in force (2026-12-31, Ari: no way to say Tuesday's watering is not needed
	// after the weather changed): cancel it, or modify its day and litres, with a note. frDay fills it in.
	private static String dayDialog(JSONObject accepted, java.time.LocalDate today) {
		StringBuilder options = new StringBuilder();
		JSONArray dates = accepted.getJSONArray("Dates");
		for (int i = 0; i < dates.length(); i++) options.append("<option value=\"").append(esc(dates.getString(i))).append("\">").append(dayName(java.time.LocalDate.parse(dates.getString(i)), today)).append("</option>");
		return "<dialog id=\"frDayD\"><form onsubmit=\"return frDaySend(this)\" style=\"display:block\" data-today=\"" + today + "\" data-ms=\"" + accepted.optLong("Created Ms") + "\"><h2 id=\"frDayT\"></h2><div id=\"frDayS\" class=\"m\"></div><div class=\"fi\">"
				+ "<label>Day</label><select name=\"day\">" + options + "</select>"
				+ "<label>Litres each</label><input name=\"litres\" type=\"number\" step=\"0.1\" min=\"0.1\" max=\"" + (long) IrrigationSchedule.MAX_LITRES + "\" inputmode=\"decimal\">"
				+ "<label>Note</label><textarea name=\"note\" rows=\"2\" maxlength=\"" + IrrigationSchedule.MAX_NOTE_CHARS + "\" placeholder=\"e.g. the weather changed, not necessary\"></textarea>"
				+ "<label for=\"frCode5\">6-digit code</label><input id=\"frCode5\" inputmode=\"numeric\" maxlength=\"6\" autocomplete=\"one-time-code\"></div>"
				+ "<div class=\"cb\"><button type=\"button\" id=\"frDayC\" class=\"cbad stop\" onclick=\"this.form.dataset.what='cancel';this.form.requestSubmit()\">Cancel irrigation</button>"
				+ "<button id=\"frDayB\" class=\"cbad irr\">Save changes</button><button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Close</button></div>"
				+ "<div id=\"frDayMsg\" class=\"msg\"></div></form></dialog>";
	}

	private static boolean sameSchedule(JSONObject p, JSONObject accepted) {
		return accepted != null && accepted.optLong("Created Ms") == p.optLong("Created Ms");
	}

	// whether this schedule, or an older one, is in force; accepted: the one accepted last, or null
	private static String scheduleState(JSONObject p, JSONObject accepted, java.time.LocalDate today) {
		if (accepted == null || IrrigationSchedule.over(accepted)) return "Not accepted: only a recommendation. Once accepted, the irrigation tasks, calendars and area colours follow it up to its last day, instead of the area settings.";
		boolean same = sameSchedule(p, accepted);
		return (same ? "&#10003; <b>Accepted</b> " + esc(accepted.optString("Accepted At")) : "Not accepted. The schedule made " + esc(accepted.optString("Created")) + " is still in force") + ", until "
				+ dayName(java.time.LocalDate.parse(IrrigationSchedule.lastDate(accepted)), today) + ". The tasks, calendars and area colours follow it" + (same ? "." : " until you accept this one.");
	}

	// The foot of the popup: "Accept schedule" (acceptSchedule, with the code), and "Stop using it" for the one in force.
	private static String acceptBox(JSONObject p, JSONObject accepted, java.time.LocalDate today) {
		boolean inForce = accepted != null && !IrrigationSchedule.over(accepted), same = inForce && sameSchedule(p, accepted);
		StringBuilder sb = new StringBuilder("<div style=\"margin-top:10px;padding-top:10px;border-top:1px solid var(--line)\"><div class=\"m\">").append(scheduleState(p, accepted, today)).append("</div>");
		boolean offer = !same && !IrrigationSchedule.over(p);
		if (offer || inForce) {
			sb.append(CODE_BOX).append("<div class=\"cb\">");
			if (offer) sb.append("<button class=\"cbad rec\" onclick=\"return frAct({Action:'acceptSchedule','Created Ms':").append(p.optLong("Created Ms")).append("},'frAcceptMsg')\">Accept schedule</button>");
			if (inForce) sb.append("<button class=\"sec\" onclick=\"return confirm('Stop using the accepted schedule and go back to the area settings?') && frAct({Action:'cancelSchedule'},'frAcceptMsg')\">Stop using ").append(same ? "it" : "the old one").append("</button>");
			sb.append("</div><div id=\"frAcceptMsg\" class=\"msg\"></div>");
		}
		return sb.append("</div>").toString();
	}

	// Under an area's irrigation task: what the schedule says for it, as the task only counts days. "" when it has no say.
	private static String planLine(JSONObject p, String label, String area, java.time.LocalDate today, java.time.LocalDate from) {
		JSONArray dates = p == null ? null : p.optJSONArray("Dates");
		if (dates == null || dates.length() == 0 || dates.getString(dates.length() - 1).compareTo(today.toString()) < 0) return "";
		for (int i = 0; i < p.getJSONArray("Areas").length(); i++) {
			JSONObject a = p.getJSONArray("Areas").getJSONObject(i);
			if (!area.equals(a.optString("Area"))) continue;
			java.time.LocalDate next = IrrigationSchedule.next(a.getJSONObject("Days"), from);
			return "<div class=\"tdd\">" + label + (next == null ? " no more irrigation up to " + dayName(java.time.LocalDate.parse(IrrigationSchedule.lastDate(p)), today)
					: " next irrigation <b>" + dayName(next, today) + "</b>, " + litres(a.getJSONObject("Days").getJSONObject(next.toString()).optDouble("Litres")) + " L each") + "</div>";
		}
		return "";
	}

	private static String rainDialog() {
		return "<dialog id=\"frRainD\"><form onsubmit=\"return frRainSend(this)\" style=\"display:block\"><h2>Add Rainfall</h2><div class=\"fi\">"
				+ "<label>Day</label><input name=\"date\" type=\"date\" required>"
				+ "<label>Rain (mm)</label><input name=\"mm\" type=\"number\" step=\"0.1\" min=\"0.1\" max=\"" + (long) FieldSubjects.MAX_RAIN_MM + "\" inputmode=\"decimal\" required>"
				+ "<label>Note</label><textarea name=\"note\" rows=\"2\" maxlength=\"500\" placeholder=\"e.g. from the rain gauge in the orchard\"></textarea>"
				+ "<label for=\"frCode4\">6-digit code</label><input id=\"frCode4\" inputmode=\"numeric\" maxlength=\"6\" autocomplete=\"one-time-code\"></div>"
				+ "<div class=\"m\">Several entries on one day are added up. In an area with Rain counts towards irrigation, a day with enough rain counts as an irrigation of all of it.</div>"
				+ "<div class=\"cb\"><button>Save</button><button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Cancel</button></div>"
				+ "<div id=\"frRainMsg\" class=\"msg\"></div></form></dialog>";
	}

	// one task: its chip, the plants and beds, and a button that records it on just those (careArea with "Record Ids")
	private static String todayRow(String cls, String kind, String label, boolean late, String title, List<String> who, String area, List<String> ids, int inArea) {
		StringBuilder js = new StringBuilder("[");
		for (int i = 0; i < ids.size(); i++) js.append(i == 0 ? "" : ",").append(jsString(ids.get(i)));
		js.append("]");
		String what = ids.size() == inArea ? (inArea == 1 ? "it" : "all " + inArea) : ids.size() == 1 ? "1 plant" : ids.size() + " plants";
		String verb = kind.equals("Irrigated") ? "Irrigate" : "Fertilize";
		return "<div class=\"tdt\"><span class=\"ch todo " + cls + (late ? " late" : "") + "\" title=\"" + title + "\">" + (cls.equals("irr") ? ICON_DROP : ICON_SPROUT)
				+ "<span class=\"t\">" + label + "</span></span><div class=\"w\">" + String.join(", ", who) + "</div>"
				+ "<button class=\"cbad" + (cls.equals("irr") ? " irr" : "") + " tdb\" onclick=\"return frCareSome('" + kind + "'," + jsString(area) + "," + js + ",'" + what + "')\">"
				+ (cls.equals("irr") ? ICON_DROP : ICON_SPROUT) + verb + " " + what + "</button></div>";
	}

	private static String subjectLink(JSONObject r) {
		return "<a href=\"/fieldrecords/" + enc(r.optString("Record Id")) + "/\">" + esc(r.optString("Plant")) + "</a>";
	}

	private static void addTodo(java.util.Map<String, List<String>> todo, java.time.LocalDate d, String chip) {
		todo.computeIfAbsent(d.toString(), k -> new ArrayList<String>()).add(chip);
	}

	// "today", "tomorrow", "Sat 20 Dec"
	private static String dayName(java.time.LocalDate d, java.time.LocalDate today) {
		if (d.equals(today)) return "today";
		if (d.equals(today.plusDays(1))) return "tomorrow";
		return d.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + d.getDayOfMonth() + " "
				+ d.getMonth().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH);
	}

	// ---------------------------------------------------------------- area settings (2026-12-18)

	// The areas' settings (the Home page's cog): for each area how often it should be irrigated and fertilized. Its pill
	// is green while every plant and bed in it had it within that many days, yellow up to twice that, red after - the
	// worse of irrigation and fertilizing.
	private String areaSettingsPage() throws IOException {
		StringBuilder sb = new StringBuilder("<nav><a href=\"/fieldrecords/\">Field Records</a></nav><h1>Area settings</h1>")
				.append("<p class=\"m\">How often each area should be irrigated and fertilized. Its pill on the Home page is <span class=\"st green\">green</span> while ")
				.append("every plant and bed in it had it within that many days, <span class=\"st yellow\">yellow</span> up to twice that, <span class=\"st red\">red</span> after ")
				.append("(or when one never had it). On a day whose forecast reaches the temperature you give, every plant and bed must be irrigated that day, ")
				.append("or the pill is red. The pill shows the worst of these. Leave a box empty for no rule. ")
				.append("Tick <b>Rain counts towards irrigation</b> for an area out in the open: a day with at least that many mm of rain ")
				.append("(typed in with <a href=\"/fieldrecords/today/\">Today</a>'s Add Rainfall, or from the rain gauge) counts as an irrigation of every plant and bed in it.</p>");
		JSONObject day = FieldSubjects.dayTemperature(settings);
		sb.append("<p class=\"m\">").append(day == null ? "No forecast for today yet." : "Today's forecast reaches " + deg(day.optDouble("Max")) + " &deg;C.").append("</p>").append(CODE_BOX);
		JSONArray areas = IrrigationSchedule.areas(settings);
		List<JSONObject> subjects = FieldSubjects.subjects(settings);
		JSONObject rainDays = FieldSubjects.rainDays(settings);
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i);
			String name = a.optString("Name"), msg = "frAc" + i;
			sb.append("<div class=\"card\" id=\"area-").append(esc(name.replace(' ', '-'))).append("\"><h2><a href=\"/fieldrecords/area/").append(enc(name)).append("/\">")
					.append(esc(name)).append("</a></h2>").append(careStatus(FieldSubjects.areaCare(a, subjects, day, rainDays)))
					.append(areaCareForm(a, msg)).append("<div id=\"").append(msg).append("\" class=\"msg\"></div></div>");
		}
		if (areas.length() == 0) sb.append("<p class=\"m\">No areas yet.</p>");
		return page("Area settings", sb.toString());
	}

	private static String areaCareForm(JSONObject area, String msgId) {
		String a = jsString(area.optString("Name"));
		int irr = area.optInt("Irrigate Every Days", 0), fert = area.optInt("Fertilize Every Days", 0);
		String hot = area.has("Irrigate At Temperature") ? String.valueOf(area.optDouble("Irrigate At Temperature")).replaceAll("\\.0$", "") : "";
		return "<form class=\"acf\" onsubmit=\"return frAct({Action:'setAreaCare',Name:" + a + ",'Irrigate Every Days':this.i.value,'Fertilize Every Days':this.f.value,'Irrigate At Temperature':this.t.value,'Rain Counts':this.r.checked,'Rain At Least mm':this.rm.value},'" + msgId + "')\">"
				+ "<label class=\"m\">Irrigate every</label><input name=\"i\" type=\"number\" min=\"0\" max=\"" + FieldSubjects.MAX_CARE_DAYS + "\" value=\"" + (irr > 0 ? irr : "") + "\"><span class=\"m\">days</span>"
				+ "<label class=\"m\" style=\"margin-left:8px\">and when it is &ge;</label><input name=\"t\" type=\"number\" step=\"0.5\" min=\"-20\" max=\"60\" value=\"" + hot + "\"><span class=\"m\">&deg;C</span>"
				+ "<label class=\"m\" style=\"margin-left:8px\">Fertilize every</label><input name=\"f\" type=\"number\" min=\"0\" max=\"" + FieldSubjects.MAX_CARE_DAYS + "\" value=\"" + (fert > 0 ? fert : "") + "\"><span class=\"m\">days</span>"
				// 2026-12-20: rain counts towards irrigation, from so many mm in a day
				+ "<div style=\"margin:6px 0\"><label><input name=\"r\" type=\"checkbox\"" + (FieldSubjects.rainCounts(area) ? " checked" : "") + "> Rain counts towards irrigation</label>"
				+ "<label class=\"m\" style=\"margin-left:8px\">when at least</label><input name=\"rm\" type=\"number\" step=\"0.5\" min=\"0.5\" max=\"200\" value=\"" + FieldSubjects.mm(FieldSubjects.rainAtLeast(area)) + "\"><span class=\"m\">mm in a day</span></div>"
				+ "<button>Save</button></form>";
	}

	// whole days from that day ("yyyy-MM-dd") to today, -1 when it is not a day
	private static long daysAgo(String day) {
		try {
			return java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.parse(day), java.time.LocalDate.now());
		} catch (Exception e) {
			return -1;
		}
	}

	private static String deg(double t) {
		return t == Math.rint(t) ? String.valueOf((long) t) : String.valueOf(t);
	}

	// "Irrigated 2 days ago (every 3)" etc., coloured as the pill is
	private static String careStatus(JSONObject care) {
		StringBuilder sb = new StringBuilder();
		String[][] kinds = { { "Irrigated", "Irrigate Every Days", "Irrigated" }, { "Fertilized", "Fertilize Every Days", "Fertilized" } };
		JSONObject plan = care.optJSONObject("Schedule");   // the accepted irrigation schedule
		if (plan != null) {
			java.time.LocalDate now = java.time.LocalDate.now();
			sb.append("<span class=\"st ").append(plan.optString("Status").isEmpty() ? "none" : plan.optString("Status")).append("\" title=\"the irrigation schedule you accepted on the Today page\">Accepted schedule: ")
					.append(plan.has("Due") ? plan.optInt("Waiting") + " to irrigate, due " + dayName(java.time.LocalDate.parse(plan.optString("Due")), now)
							: plan.has("Next") ? "next irrigation " + dayName(java.time.LocalDate.parse(plan.optString("Next")), now) : "no more irrigation this week").append("</span>");
		}
		for (String[] k : kinds) {
			JSONObject x = care.optJSONObject(k[0]);
			if (x == null) continue;
			Object d = x.opt("Days");
			String when = d == null || d == JSONObject.NULL ? "never" : ((Number) d).longValue() == 0 ? "today" : ((Number) d).longValue() == 1 ? "1 day ago" : d + " days ago";
			if (x.optInt("Never") > 0 && d != null && d != JSONObject.NULL) when = x.optInt("Never") + " never, the rest " + when;
			JSONObject rain = care.optJSONObject("Rain");
			if (k[0].equals("Irrigated") && rain != null && d != null && d != JSONObject.NULL && ((Number) d).longValue() == daysAgo(rain.optString("Day"))) when += " (rain, " + FieldSubjects.mm(rain.optDouble("mm")) + " mm)";
			sb.append("<span class=\"st ").append(x.optString("Status")).append("\" title=\"the plant or bed that waited longest\">").append(k[2]).append(" ").append(when)
					.append(" (every ").append(care.optInt(k[1])).append(")</span>");
		}
		JSONObject hot = care.optJSONObject("Hot Day");
		if (hot != null) {
			int n = hot.optInt("Not Today");
			sb.append("<span class=\"st ").append(hot.optString("Status")).append("\">Hot day: ").append(deg(hot.optDouble("Max"))).append(" &deg;C forecast (&ge; ")
					.append(deg(care.optDouble("Irrigate At Temperature"))).append(") - ").append(n == 0 ? "all irrigated today" : n + " not irrigated today").append("</span>");
		} else if (plan == null && care.has("Irrigate At Temperature")) {
			sb.append("<span class=\"st none\">").append(care.optBoolean("No Forecast") ? "No forecast for today" : "Not a hot day")
					.append(" (irrigate when &ge; ").append(deg(care.optDouble("Irrigate At Temperature"))).append(" &deg;C)</span>");
		}
		if (care.optBoolean("Rain Counts")) {
			JSONObject rain = care.optJSONObject("Rain");
			sb.append("<span class=\"st none\" title=\"a day with at least this much rain counts as an irrigation here\">Rain counts (&ge; ").append(FieldSubjects.mm(care.optDouble("Rain At Least mm"))).append(" mm)")
					.append(rain == null ? "" : ", last " + dayName(java.time.LocalDate.parse(rain.optString("Day")), java.time.LocalDate.now()) + " " + FieldSubjects.mm(rain.optDouble("mm")) + " mm").append("</span>");
		}
		if (sb.length() == 0) {
			boolean rule = care.has("Irrigate Every Days") || care.has("Fertilize Every Days") || care.has("Irrigate At Temperature");
			return "<div class=\"m\">" + (rule ? "No plants or beds here yet, so no colour." : "No care rule: the pill keeps its usual colour.") + "</div>";
		}
		return "<div>" + sb + "</div>";
	}

	// ---------------------------------------------------------------- pieces

	private String subjectCard(JSONObject r) {
		JSONArray visits = r.optJSONArray("Visits");
		int n = visits == null ? 0 : visits.length();
		JSONObject last = n > 0 ? visits.getJSONObject(n - 1) : null;
		StringBuilder sb = new StringBuilder("<div class=\"card\"><h2><a href=\"/fieldrecords/").append(enc(r.optString("Record Id"))).append("/\">")
				.append(esc(r.optString("Plant"))).append("</a> <span class=\"m\">").append(esc(r.optString("Record Type", "Plant"))).append("</span></h2>")
				.append("<div>").append(irrigationLabel(r)).append("</div>")
				.append("<div class=\"m\">").append(n).append(n == 1 ? " visit" : " visits").append(", last ").append(esc(last == null ? "-" : shortTime(last.optString("Visit Time")))).append("</div>");
		if (last != null) {
			JSONObject reading = lastReading(last);
			if (reading != null) sb.append("<div class=\"m\">").append(summary(reading)).append("</div>");
			if (!last.optString("Note").isEmpty()) sb.append("<div class=\"note\">").append(esc(last.optString("Note"))).append("</div>");
			sb.append(thumbs(r.optString("Record Id"), last, 4));
		}
		sb.append(careBadges(r)).append(lastCare(r));
		return sb.append("</div>").toString();
	}

	// ---------------------------------------------------------------- care (2026-12-03)

	// Claude's last structured advice for this plant ({"Irrigate Litres", "Fertilize", "Why"} on the newest analysis
	// that has one), or null - analyses before 2026-12-03 have none, and then the badges just say Irrigate / Fertilize.
	public static JSONObject recommendation(JSONObject r) {
		JSONArray visits = r.optJSONArray("Visits");
		for (int i = (visits == null ? 0 : visits.length()) - 1; i >= 0; i--) {
			JSONArray analyses = visits.getJSONObject(i).optJSONArray("Analyses");
			for (int j = (analyses == null ? 0 : analyses.length()) - 1; j >= 0; j--) {
				JSONObject rec = analyses.getJSONObject(j).optJSONObject("Recommendation");
				if (rec != null) return rec;
			}
		}
		return null;
	}

	private static String litres(double l) {
		return l == Math.rint(l) ? String.valueOf((long) l) : String.valueOf(Math.round(l * 10) / 10.0);
	}

	// the care buttons' icons (2026-12-18)
	private static final String SVG = "<svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\">";
	private static final String ICON_DROP = SVG + "<path d=\"M12 2.7c-3.5 4.5-6.3 8.2-6.3 11.6a6.3 6.3 0 0 0 12.6 0c0-3.4-2.8-7.1-6.3-11.6z\"/></svg>";
	private static final String ICON_SPROUT = SVG + "<path d=\"M12 21v-9\"/><path d=\"M12 12C12 7.6 9 5 4 5c0 4.4 3 7 8 7z\"/><path d=\"M12 14c0-3.9 2.7-6.2 7.5-6.2 0 3.9-2.7 6.2-7.5 6.2z\"/></svg>";
	private static final String ICON_RAIN = SVG + "<path d=\"M7 15a4.5 4.5 0 0 1-.6-9 6 6 0 0 1 11.3 1.5A3.8 3.8 0 0 1 17.5 15z\"/><path d=\"M8 18l-1 3\"/><path d=\"M12 18l-1 3\"/><path d=\"M16 18l-1 3\"/></svg>";
	private static final String ICON_CAMERA = SVG + "<path d=\"M4 8h3l2-3h6l2 3h3a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1z\"/><circle cx=\"12\" cy=\"13.5\" r=\"3.5\"/></svg>";

	// "Irrigate X L" (X from Claude), "Fertilize" (green when Claude recommends it) - each opens the care popup - and
	// "Photo" (2026-12-18), the camera: a photo and a note for Claude, without Paula.
	private static String careBadges(JSONObject r) {
		JSONObject rec = recommendation(r);
		double l = rec == null ? Double.NaN : rec.optDouble("Irrigate Litres", Double.NaN);
		boolean fert = rec != null && rec.optBoolean("Fertilize");
		String id = jsString(r.optString("Record Id")), name = jsString(r.optString("Plant"));
		String why = rec == null ? "" : rec.optString("Why");
		return "<div class=\"cb\"><button class=\"cbad irr\" title=\"" + esc(why.isEmpty() ? "Record a watering" : why) + "\" onclick=\"return frCare('Irrigated'," + id + "," + name + ","
				+ (Double.isNaN(l) ? "null" : litres(l)) + ")\">" + ICON_DROP + "Irrigate" + (Double.isNaN(l) ? "" : " " + litres(l) + " L") + "</button>"
				+ "<button class=\"cbad" + (fert ? " rec" : "") + "\" title=\"" + esc(fert ? "Claude recommends feeding" + (why.isEmpty() ? "" : ": " + why) : "Record a feed") + "\" onclick=\"return frCare('Fertilized'," + id + "," + name + ",null)\">" + ICON_SPROUT + "Fertilize</button>"
				+ "<button class=\"cbad cam\" title=\"Take a photo of it for Claude to look at\" onclick=\"return frShot(" + id + "," + name + ")\">" + ICON_CAMERA + "Photo</button></div>";
	}

	private static String careText(JSONObject c) {
		StringBuilder sb = new StringBuilder(esc(c.optString("Kind")));
		if (c.has("Litres")) sb.append(" ").append(litres(c.optDouble("Litres"))).append(" L");
		JSONArray in = c.optJSONArray("Inputs");
		for (int i = 0; in != null && i < in.length(); i++) {
			JSONObject x = in.getJSONObject(i);
			sb.append(i == 0 ? " " : " + ").append(litres(x.optDouble("Amount"))).append(" ").append(esc(x.optString("Unit"))).append(" ")
					.append("<a href=\"/fieldrecords/inputs/").append(enc(x.optString("Input Id"))).append("/\">").append(esc(x.optString("Name").isEmpty() ? x.optString("Input Id") : x.optString("Name"))).append("</a>");
		}
		return sb.toString();
	}

	// "Last irrigation 5 days ago" and "Last fed 2 days ago" (2026-12-04, Ari): whole calendar days on Annabelle's clock,
	// no hours. Care Times are "yyyy-MM-dd HH:mm" local; the latest Time wins (a round can be entered a day late).
	static String lastIrrigationLabel(JSONObject r) {
		return lastIrrigationLabel(r, null, 0);
	}

	// rainDay (2026-12-20): the latest day whose rain counts as irrigation in its area (FieldSubjects.lastRainDay), or
	// null; when it is later than the last irrigation, the label says so: "Last irrigation yesterday (rain, 12 mm)".
	static String lastIrrigationLabel(JSONObject r, java.time.LocalDate rainDay, double rainMm) {
		return careAgeLabel(r, "Irrigated", "Last irrigation", "No irrigation recorded", "lirr", rainDay, rainMm)
				+ " " + careAgeLabel(r, "Fertilized", "Last fed", "Never fed", "lirr fed", null, 0);
	}

	// the label with the rain of the subject's area
	private String irrigationLabel(JSONObject r) {
		java.time.LocalDate rain = null;
		JSONObject rainDays = null;
		String area = r.optString("Area", "");
		JSONArray all;
		try {
			all = area.isEmpty() ? null : FieldSubjects.areas(settings);
		} catch (IOException e) {
			all = null;   // the label without the rain
		}
		if (all != null) {
			for (int i = 0; i < all.length(); i++) {
				if (!all.getJSONObject(i).optString("Name").equals(area) || !FieldSubjects.rainCounts(all.getJSONObject(i))) continue;
				rainDays = FieldSubjects.rainDays(settings);
				rain = FieldSubjects.lastRainDay(all.getJSONObject(i), rainDays);
			}
		}
		return lastIrrigationLabel(r, rain, rain == null ? 0 : FieldSubjects.rainOn(rainDays, rain.toString()));
	}

	private static String careAgeLabel(JSONObject r, String kind, String label, String none, String cls, java.time.LocalDate rainDay, double rainMm) {
		JSONArray care = r.optJSONArray("Care");
		String latest = "";
		for (int i = 0; care != null && i < care.length(); i++) {
			JSONObject c = care.getJSONObject(i);
			if (kind.equals(c.optString("Kind")) && c.optString("Time").compareTo(latest) > 0) latest = c.optString("Time");
		}
		if (rainDay != null && rainDay.toString().compareTo(latest.length() >= 10 ? latest.substring(0, 10) : "") > 0) {
			long days = java.time.temporal.ChronoUnit.DAYS.between(rainDay, java.time.LocalDate.now());
			return "<span class=\"" + cls + "\" title=\"rain on " + rainDay + (latest.isEmpty() ? "" : "; last irrigated " + esc(latest)) + "\">" + label + " "
					+ (days <= 0 ? "today" : days == 1 ? "yesterday" : days + " days ago") + " (rain, " + FieldSubjects.mm(rainMm) + " mm)</span>";
		}
		String text;
		if (latest.length() < 10) {
			text = none;
		} else {
			try {
				long days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.parse(latest.substring(0, 10)), java.time.LocalDate.now());
				text = label + " " + (days <= 0 ? "today" : days == 1 ? "yesterday" : days + " days ago");
			} catch (java.time.format.DateTimeParseException e) {
				text = label + " " + latest;
			}
		}
		return "<span class=\"" + cls + "\" title=\"" + esc(latest) + "\">" + text + "</span>";
	}

	private static String lastCare(JSONObject r) {
		JSONArray care = r.optJSONArray("Care");
		if (care == null || care.length() == 0) return "";
		StringBuilder sb = new StringBuilder("<div class=\"m\">");
		java.util.Set<String> kinds = new java.util.HashSet<String>();
		for (int i = care.length() - 1; i >= 0 && kinds.size() < 2; i--) {
			JSONObject c = care.getJSONObject(i);
			if (!kinds.add(c.optString("Kind"))) continue;
			sb.append(kinds.size() > 1 ? " &middot; " : "").append(careText(c)).append(", ").append(esc(c.optString("Time")));
		}
		return sb.append("</div>").toString();
	}

	// The popup the badges open, once per page: litres or fertilizer rows, when, a note, the code.
	private String careDialog() throws IOException {
		StringBuilder opts = new StringBuilder("<option value=\"\">Choose...</option>");
		for (JSONObject in : FieldInputs.list(settings)) {
			String st = in.optString("State");
			if (st.equals("Identifying") || st.equals("Failed") || in.optString("Name").isEmpty()) continue;
			String unit = in.optString("Unit");
			if (!java.util.Arrays.asList(FieldSubjects.UNITS).contains(unit)) unit = "Liquid".equals(in.optString("Form")) ? "ml" : "g";
			opts.append("<option value=\"").append(esc(in.optString("Input Id"))).append("\" data-unit=\"").append(unit).append("\">").append(esc(in.optString("Name")))
					.append(in.optString("Brand").isEmpty() ? "" : " (" + esc(in.optString("Brand")) + ")").append("</option>");
		}
		StringBuilder units = new StringBuilder();
		for (String u : FieldSubjects.UNITS) units.append("<option>").append(u).append("</option>");
		return "<template id=\"frRowT\"><div class=\"row\"><select class=\"in\">" + opts + "</select><input class=\"amt\" type=\"number\" step=\"any\" min=\"0\" placeholder=\"qty\"><select class=\"un\">" + units + "</select></div></template>"
				+ "<dialog id=\"frCareD\"><form onsubmit=\"return frCareSend(this)\" style=\"display:block\"><h2 id=\"frCareT\"></h2><div class=\"fi\">"
				+ "<label class=\"irr\">Litres</label><input class=\"irr\" name=\"litres\" type=\"number\" step=\"any\" min=\"0\">"
				+ "<label class=\"fer\">Fertilizer</label><div class=\"fer\"><div id=\"frRows\"></div><button type=\"button\" class=\"sec\" onclick=\"return frRow()\">+ Another</button> "
				+ "<a href=\"/fieldrecords/inputs/\" class=\"m\">New fertilizer (photo of the bag)</a></div>"
				+ "<label>When</label><input name=\"time\" type=\"datetime-local\">"
				+ "<label>Note</label><textarea name=\"note\" rows=\"2\" maxlength=\"1000\"></textarea>"
				+ "<label for=\"frCode2\">6-digit code</label><input id=\"frCode2\" inputmode=\"numeric\" maxlength=\"6\" autocomplete=\"one-time-code\"></div>"
				+ "<div class=\"cb\"><button>Save</button><button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Cancel</button></div>"
				+ "<div id=\"frCareMsg\" class=\"msg\"></div></form></dialog>"
				// the camera button's popup (2026-12-18): capture opens the phone's camera; a computer offers a file
				+ "<dialog id=\"frShotD\"><form onsubmit=\"return frShotSend(this)\" style=\"display:block\"><h2 id=\"frShotT\"></h2><div class=\"fi\">"
				+ "<label>Photo</label><input name=\"photo\" type=\"file\" accept=\"image/*\" capture=\"environment\">"
				+ "<label>What you noticed</label><textarea name=\"note\" rows=\"3\" maxlength=\"1000\" placeholder=\"e.g. yellow spots on the new leaves\"></textarea>"
				+ "<label for=\"frCode3\">6-digit code</label><input id=\"frCode3\" inputmode=\"numeric\" maxlength=\"6\" autocomplete=\"one-time-code\"></div>"
				+ "<div class=\"m\">It becomes a visit of its own; Claude looks at the photo and your note (when Analysis is on).</div>"
				+ "<div class=\"cb\"><button>Send</button><button type=\"button\" class=\"sec\" onclick=\"this.closest('dialog').close()\">Cancel</button></div>"
				+ "<div id=\"frShotMsg\" class=\"msg\"></div></form></dialog>";
	}

	private static String areaSelect(String name, String selected, JSONArray areas) {
		StringBuilder sb = new StringBuilder("<select class=\"frArea\" name=\"").append(name).append("\"><option value=\"\">No area</option>");
		for (int i = 0; i < areas.length(); i++) {
			String a = areas.getJSONObject(i).optString("Name");
			sb.append("<option value=\"").append(esc(a)).append("\"").append(a.equals(selected) ? " selected" : "").append(">").append(esc(a)).append("</option>");
		}
		return sb.append("</select>").toString();
	}

	// Read here, not through FieldRecordAnalyzer: that class needs the Anthropic SDK, and the pages must work without it.
	private boolean analysisOn() {
		java.util.Properties p = new java.util.Properties();
		File f = new File(settings.root, "analysis.properties");
		if (f.isFile()) {
			try (java.io.InputStream in = new java.io.FileInputStream(f)) {
				p.load(in);
			} catch (IOException e) {
				return false;
			}
		}
		return "claude".equalsIgnoreCase(p.getProperty("provider", "none").trim());
	}

	private static String thumbs(String recordId, JSONObject visit, int max) {
		JSONArray photos = visit.optJSONArray("Photos");
		if (photos == null || photos.length() == 0) return "";
		StringBuilder sb = new StringBuilder("<div class=\"ph\">");
		for (int i = 0; i < photos.length() && i < max; i++) {
			String href = "/fieldrecords/" + enc(recordId) + "/" + enc(photos.getJSONObject(i).optString("File"));
			sb.append("<a href=\"").append(href).append("\"><img loading=\"lazy\" src=\"").append(href).append("\" alt=\"photo\"></a>");
		}
		return sb.append("</div>").toString();
	}

	private static JSONObject lastReading(JSONObject visit) {
		JSONArray r = visit.optJSONArray("Readings");
		return r == null || r.length() == 0 ? null : r.getJSONObject(r.length() - 1);
	}

	private static String summary(JSONObject r) {
		StringBuilder sb = new StringBuilder();
		for (String[] c : VALUES) sb.append(c[1]).append(" ").append(num(r, c[0], Integer.parseInt(c[2]))).append(" &middot; ");
		return sb.substring(0, sb.length() - " &middot; ".length());
	}

	private static String num(JSONObject r, String key, int decimals) {
		if (!r.has(key)) return "&ndash;";
		return String.format("%." + decimals + "f", r.optDouble(key));
	}

	private static String shortTime(String iso) {
		return iso.matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d.*Z") ? iso.substring(0, 10) + " " + iso.substring(11, 16) + " UTC" : iso;
	}

	private static String page(String title, String body) {
		return "<!doctype html><html><head>" + STYLE + "<title>" + esc(title) + "</title>" + SCRIPT + "</head><body>" + body + "</body></html>";
	}

	private static JSONObject read(File f) throws IOException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
		}
	}

	private static String enc(String s) {
		try {
			return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
		} catch (Exception e) {
			return s;
		}
	}

	private static String esc(String s) {
		return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
	}

	// a JS string literal, safe inside a double-quoted HTML attribute
	private static String jsString(String s) {
		return esc(JSONObject.quote(s));
	}

	private static void file(HttpExchange ex, File f) throws IOException {
		ex.getResponseHeaders().set("Content-Type", f.getName().endsWith(".jpg") ? "image/jpeg" : "application/json; charset=utf-8");
		ex.sendResponseHeaders(200, f.length());
		try (OutputStream out = ex.getResponseBody()) {
			Files.copy(f.toPath(), out);
		}
	}

	private static void redirect(HttpExchange ex, String to) throws IOException {
		ex.getResponseHeaders().set("Location", to);
		ex.sendResponseHeaders(302, -1);
		ex.close();
	}

	private static void json(HttpExchange ex, String body) throws IOException {
		byte[] b = body.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");  // PaulaDeployer reads it from its Pi
		ex.sendResponseHeaders(200, b.length);
		try (OutputStream out = ex.getResponseBody()) {
			out.write(b);
		}
	}

	private static void html(HttpExchange ex, int code, String body) throws IOException {
		byte[] b = body.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
		ex.sendResponseHeaders(code, b.length);
		try (OutputStream out = ex.getResponseBody()) {
			out.write(b);
		}
	}
}
