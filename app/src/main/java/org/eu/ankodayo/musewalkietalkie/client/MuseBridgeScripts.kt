package org.eu.ankodayo.musewalkietalkie.client

/**
 * Museの画面に注入するJavaScript。
 *
 * どれも「(function(cfg){...})」の形の関数式で、Kotlin側が末尾に (設定JSON) を
 * 付けて実行する。発話などの可変の値は必ず設定JSON経由で渡し、スクリプト本文に
 * 文字列連結で埋め込まない（記号や改行でスクリプトが壊れるのを防ぐため）。
 *
 * 注意: Kotlinの生文字列の中なので、JavaScript側でドル記号は使わないこと。
 */
internal object MuseBridgeScripts {

    /** ページ側からアプリへ通知するための窓口の名前。 */
    const val BRIDGE_NAME = "MuseWalkieBridge"

    /** 入力欄の候補（上から順に試す）。設定で上書きされた場合はそれが先頭に入る。 */
    val DEFAULT_INPUT_SELECTORS = listOf(
        "textarea",
        "[contenteditable=\"true\"][role=\"textbox\"]",
        "[role=\"textbox\"]",
        "[contenteditable=\"true\"]",
    )

    /**
     * 接続確認用。いまの画面に入力欄と窓口があるかを調べて、JSON文字列で返す。
     * 設定: { inputSelectors: [..] }
     */
    val PROBE = """
(function(cfg){
  function visible(el){
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    var s = getComputedStyle(el);
    return s.visibility !== 'hidden' && s.display !== 'none';
  }
  var level = -1;
  for (var i = 0; i < cfg.inputSelectors.length && level < 0; i++) {
    var list;
    try { list = document.querySelectorAll(cfg.inputSelectors[i]); } catch (e) { continue; }
    for (var j = 0; j < list.length; j++) { if (visible(list[j])) { level = i; break; } }
  }
  return JSON.stringify({
    href: location.href,
    ready: document.readyState,
    inputLevel: level,
    hasBridge: !!window.MuseWalkieBridge
  });
})
""".trimIndent()

    /**
     * 送信と返事の監視。
     *
     * 流れ:
     *   1. 入力欄を探して発話を入れ、送信ボタンを押す
     *   2. 自分の発話が画面に現れるのを待つ（＝送信できた確認。これを「目印」にする）
     *   3. 目印の後ろに現れた要素を返事として読み取る
     *   4. 「停止ボタンが消えた」かつ「返事の文字が一定時間変わらない」で完了とする
     *
     * 進み具合は窓口経由でアプリへ通知する（type: sent / started / need_enter / done / error）。
     * 通知には毎回、設定で渡された合言葉(nonce)を付ける。
     *
     * 設定: { nonce, text, inputSelectors, sendSelector, stopSelector, replySelector,
     *         sentTimeoutMs, startTimeoutMs, settleMs, settleNoStopMs, maxChars }
     * 戻り値: 'STARTED' / 'NO_BRIDGE' / 'NO_INPUT'
     */
    val SEND = """
(function(cfg){
  var bridge = window.MuseWalkieBridge;
  if (!bridge) return 'NO_BRIDGE';

  // 前回の監視が残っていたら止める。
  if (window.__mwCancel) { try { window.__mwCancel(); } catch (e) {} }
  var cancelled = false;
  var timers = [];
  window.__mwCancel = function(){ cancelled = true; timers.forEach(function(t){ clearTimeout(t); }); };
  function later(fn, ms){ timers.push(setTimeout(function(){ if (!cancelled) fn(); }, ms)); }
  function post(o){ o.nonce = cfg.nonce; try { bridge.postMessage(JSON.stringify(o)); } catch (e) {} }

  function norm(s){ return (s || '').replace(/\s+/g, ' ').trim(); }
  function visible(el){
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    var s = getComputedStyle(el);
    return s.visibility !== 'hidden' && s.display !== 'none';
  }
  function isDisabled(b){ return !!b.disabled || b.getAttribute('aria-disabled') === 'true'; }
  function labelOf(b){
    return (b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '') + ' ' +
      (b.getAttribute('data-testid') || '') + ' ' + norm(b.innerText).slice(0, 20);
  }
  var STOP_RE = /stop|停止|中止|中断/i;
  var SEND_RE = /send|submit|送信/i;

  // ---- 入力欄 ----
  function findInput(){
    for (var i = 0; i < cfg.inputSelectors.length; i++) {
      var list;
      try { list = document.querySelectorAll(cfg.inputSelectors[i]); } catch (e) { continue; }
      var best = null, bestBottom = -1;
      for (var j = 0; j < list.length; j++) {
        if (!visible(list[j])) continue;
        var b = list[j].getBoundingClientRect().bottom;
        if (b >= bestBottom) { best = list[j]; bestBottom = b; }
      }
      if (best) return { el: best, level: i };
    }
    return null;
  }
  function inputText(input){
    var tag = input.tagName;
    return norm((tag === 'TEXTAREA' || tag === 'INPUT') ? input.value : input.innerText);
  }
  function setText(input, text){
    input.focus();
    try {
      if (typeof input.select === 'function') {
        input.select();
      } else {
        var range = document.createRange();
        range.selectNodeContents(input);
        var sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(range);
      }
      document.execCommand('insertText', false, text);
    } catch (e) {}
    if (inputText(input).indexOf(norm(text)) >= 0) return;
    // execCommandが効かなかった場合の予備手段。
    if (input.tagName === 'TEXTAREA' || input.tagName === 'INPUT') {
      var proto = input.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
      if (desc && desc.set) desc.set.call(input, text); else input.value = text;
    } else {
      input.textContent = text;
    }
    input.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
  }

  // ---- 送信ボタン ----
  function findSend(input){
    if (cfg.sendSelector) {
      try {
        var c = document.querySelectorAll(cfg.sendSelector);
        for (var k = c.length - 1; k >= 0; k--) {
          if (visible(c[k]) && !isDisabled(c[k])) return { el: c[k], level: 0 };
        }
      } catch (e) {}
    }
    var el = input, firstButtons = null;
    for (var i = 0; i < 7 && el.parentElement; i++) {
      el = el.parentElement;
      var bs = Array.prototype.slice.call(el.querySelectorAll('button,[role="button"]')).filter(visible);
      if (bs.length && !firstButtons) firstButtons = bs;
      for (var j = 0; j < bs.length; j++) {
        var l = labelOf(bs[j]);
        if (SEND_RE.test(l) && !STOP_RE.test(l) && !isDisabled(bs[j])) return { el: bs[j], level: 1 };
      }
      var sub = el.querySelector('button[type="submit"]');
      if (sub && visible(sub) && !isDisabled(sub)) return { el: sub, level: 1 };
    }
    // 名前の付いていない送信ボタン向けの予備: 文字を入れた後に「新しく押せるように
    // なったボタン」だけを候補にする。最初から押せるボタン（添付やマイクなど）は
    // 誤操作になるので押さない。候補が無ければ null を返し、Enterキーに任せる。
    if (firstButtons) {
      for (var m = firstButtons.length - 1; m >= 0; m--) {
        if (!isDisabled(firstButtons[m]) && !enabledBefore.has(firstButtons[m])) return { el: firstButtons[m], level: 2 };
      }
    }
    return null;
  }
  // ---- 停止ボタン（生成中の目印）----
  function stopVisible(){
    if (cfg.stopSelector) {
      try {
        var c = document.querySelectorAll(cfg.stopSelector);
        for (var k = 0; k < c.length; k++) { if (visible(c[k])) return true; }
      } catch (e) {}
      return false;
    }
    var bs = document.querySelectorAll('button,[role="button"]');
    for (var i = 0; i < bs.length; i++) {
      var b = bs[i];
      var l = (b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '') + ' ' + (b.getAttribute('data-testid') || '');
      if (STOP_RE.test(l) && visible(b)) return true;
    }
    return false;
  }

  // ---- 目印（自分の発話）----
  var want = norm(cfg.text);
  function matches(input){
    var out = [];
    var all = document.querySelectorAll('div,p,span,li,article,section,pre,blockquote');
    var scanned = 0;
    for (var i = all.length - 1; i >= 0 && scanned < 4000; i--) {
      var el = all[i];
      scanned++;
      var tc = el.textContent;
      if (!tc || tc.length < want.length * 0.5 || tc.length > want.length + 200) continue;
      if (el.contains(input) || input.contains(el)) continue;
      if (norm(el.innerText) === want) out.push(el);
    }
    return out; // 文書の後ろにあるもの・深いものが先頭に来る
  }

  // ---- 返事の読み取り ----
  function cleanText(el){
    var c = el.cloneNode(true);
    var junk = c.querySelectorAll('button,[role="button"],svg,time,script,style,img,video,[aria-hidden="true"]');
    for (var i = 0; i < junk.length; i++) junk[i].remove();
    var brs = c.querySelectorAll('br');
    for (var j = 0; j < brs.length; j++) brs[j].replaceWith('\n');
    var blocks = c.querySelectorAll('p,div,li,h1,h2,h3,h4,pre,tr,blockquote');
    for (var k = 0; k < blocks.length; k++) blocks[k].insertAdjacentText('beforeend', '\n');
    var lines = c.textContent.split('\n');
    var kept = [];
    for (var m = 0; m < lines.length; m++) { var t = norm(lines[m]); if (t) kept.push(t); }
    return kept.join('\n');
  }
  function replyAfter(anchor, input){
    if (cfg.replySelector) {
      try {
        var list = document.querySelectorAll(cfg.replySelector);
        for (var i = list.length - 1; i >= 0; i--) {
          var e = list[i];
          if ((anchor.compareDocumentPosition(e) & Node.DOCUMENT_POSITION_FOLLOWING) && !e.contains(input)) {
            return cleanText(e);
          }
        }
      } catch (err) {}
      return '';
    }
    // セレクタ無しの自動判定: 目印から親へ上りながら、後ろに続く要素の文字を探す。
    var el = anchor;
    for (var d = 0; d < 12 && el.parentElement && el !== document.body; d++) {
      var parts = [];
      var sib = el.nextElementSibling;
      while (sib) {
        // 入力欄を含む枠、画面に見えていない要素、スクリプト類は返事ではない。
        if (!sib.contains(input) && !/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|LINK)$/.test(sib.tagName) && visible(sib)) {
          var t = cleanText(sib);
          if (t) parts.push(t);
        }
        sib = sib.nextElementSibling;
      }
      if (parts.length) return parts.join('\n');
      el = el.parentElement;
    }
    return '';
  }

  // ---- 実行 ----
  var found = findInput();
  if (!found) return 'NO_INPUT';
  var input = found.el;

  // 過去に同じ文言を送っていた場合に備え、送信前からある一致は目印にしない。
  var old = new WeakSet();
  matches(input).forEach(function(e){ old.add(e); });

  // 文字を入れる前から押せる状態のボタンを控えておく（送信ボタンの予備判定で使う）。
  var enabledBefore = new WeakSet();
  (function(){
    var bs = document.querySelectorAll('button,[role="button"]');
    for (var i = 0; i < bs.length; i++) { if (visible(bs[i]) && !isDisabled(bs[i])) enabledBefore.add(bs[i]); }
  })();

  setText(input, cfg.text);

  var t0 = Date.now();
  var sendLevel = -1;
  var anchor = null;
  var enterAsked = false;
  var stopSeen = false;
  var started = false;
  var last = '';
  var lastChange = 0;

  function findAnchor(allowOld){
    var ms = matches(input);
    for (var i = 0; i < ms.length; i++) { if (allowOld || !old.has(ms[i])) return ms[i]; }
    return null;
  }

  function tick(){
    var now = Date.now();
    var elapsed = now - t0;
    if (!anchor) {
      anchor = findAnchor(false);
      if (anchor) {
        post({ type: 'sent' });
      } else {
        // ボタンで送れていないようなら、アプリ側から本物のEnterキーを送ってもらう。
        if (!enterAsked && elapsed > 2500 && inputText(input)) {
          enterAsked = true;
          input.focus();
          post({ type: 'need_enter' });
        }
        if (elapsed > cfg.sentTimeoutMs) { post({ type: 'error', code: 'NOT_SENT' }); return; }
        later(tick, 300);
        return;
      }
    }
    if (!document.contains(anchor)) {
      // 画面の描き直しで目印が差し替わった場合は探し直す。
      anchor = findAnchor(true) || anchor;
    }
    var sv = stopVisible();
    if (sv) stopSeen = true;
    var txt = document.contains(anchor) ? replyAfter(anchor, input) : last;
    if (txt !== last) {
      last = txt;
      lastChange = now;
      if (txt && !started) { started = true; post({ type: 'started' }); }
    }
    if (!started && !sv && elapsed > cfg.startTimeoutMs) {
      post({ type: 'error', code: 'NO_REPLY_START' });
      return;
    }
    // 停止ボタンを一度も観測できていない場合は、文字の沈静化だけが頼りなので長めに待つ。
    var settle = stopSeen ? cfg.settleMs : cfg.settleNoStopMs;
    if (started && !sv && last && now - lastChange >= settle) {
      post({
        type: 'done',
        text: last.slice(0, cfg.maxChars),
        stopSeen: stopSeen,
        inputLevel: found.level,
        sendLevel: sendLevel,
        usedEnter: enterAsked
      });
      return;
    }
    later(tick, 300);
  }

  // 入力が画面側に反映されて送信ボタンが有効になるのを少し待ってから押す。
  later(function(){
    var btn = findSend(input);
    if (btn) {
      sendLevel = btn.level;
      btn.el.click();
    } else {
      sendLevel = 9;
      enterAsked = true;
      input.focus();
      post({ type: 'need_enter' });
    }
    later(tick, 300);
  }, 250);

  return 'STARTED';
})
""".trimIndent()

    /** 進行中の監視を止める。 */
    const val CANCEL = "(function(){ if (window.__mwCancel) { try { window.__mwCancel(); } catch (e) {} } })()"

    /**
     * 画面構造の採取（セレクタ確定のための調査用）。
     *
     * 入力欄まわりと会話部分の「骨組み」（タグ名と属性）を文字列で返す。
     * 本文の文字は先頭30文字までに切り詰める。入力欄に入力中の文字は含めない。
     * 設定: { inputSelectors: [..] }
     */
    val CAPTURE = """
(function(cfg){
  var out = [];
  function norm(s){ return (s || '').replace(/\s+/g, ' ').trim(); }
  function visible(el){
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    var s = getComputedStyle(el);
    return s.visibility !== 'hidden' && s.display !== 'none';
  }
  function openTag(el){
    var s = '<' + el.tagName.toLowerCase();
    for (var i = 0; i < el.attributes.length; i++) {
      var a = el.attributes[i];
      if (a.name === 'style' || a.name === 'd' || a.name === 'value' || a.name === 'src' || a.name === 'href') continue;
      var v = a.value || '';
      if (v.length > 90) v = v.slice(0, 90) + '...';
      s += ' ' + a.name + '="' + v + '"';
    }
    return s + '>';
  }
  function ownText(el){
    var t = '';
    for (var i = 0; i < el.childNodes.length; i++) {
      if (el.childNodes[i].nodeType === 3) t += el.childNodes[i].nodeValue;
    }
    t = norm(t);
    return t.length > 30 ? t.slice(0, 30) + '...' : t;
  }
  var budget = 0;
  function skel(el, depth, maxDepth, skipText){
    if (budget <= 0) return;
    budget--;
    var pad = '';
    for (var i = 0; i < depth; i++) pad += '  ';
    var tag = el.tagName.toLowerCase();
    if (tag === 'svg') { out.push(pad + '<svg/>'); return; }
    if (tag === 'script' || tag === 'style') return;
    var t = skipText ? '' : ownText(el);
    out.push(pad + openTag(el) + (t ? ' "' + t + '"' : ''));
    if (depth >= maxDepth) { if (el.children.length) out.push(pad + '  ...(' + el.children.length + ')'); return; }
    for (var j = 0; j < el.children.length; j++) skel(el.children[j], depth + 1, maxDepth, skipText);
  }

  out.push('== MuseWalkieTalkie 画面構造の採取 ==');
  out.push('url: ' + location.origin + location.pathname);
  out.push('title: ' + document.title);
  out.push('ua: ' + navigator.userAgent);
  out.push('viewport: ' + window.innerWidth + 'x' + window.innerHeight);
  out.push('bridge: ' + (!!window.MuseWalkieBridge));
  out.push('');

  out.push('== 入力欄の候補 ==');
  var input = null;
  for (var i = 0; i < cfg.inputSelectors.length; i++) {
    var list;
    try { list = document.querySelectorAll(cfg.inputSelectors[i]); } catch (e) { continue; }
    for (var j = 0; j < list.length; j++) {
      var v = visible(list[j]);
      out.push('[' + i + '] ' + cfg.inputSelectors[i] + ' visible=' + v + ' ' + openTag(list[j]));
      if (v && !input) input = list[j];
    }
  }
  if (!input) out.push('(見つかりません)');
  out.push('');

  if (input) {
    out.push('== 入力欄から上の階層（近い順）==');
    var chain = input;
    for (var k = 0; k < 8 && chain; k++) {
      out.push(k + ': ' + openTag(chain) + ' children=' + chain.children.length);
      chain = chain.parentElement;
    }
    out.push('');

    out.push('== 入力欄まわりの骨組み（入力中の文字は含めません）==');
    var comp = input;
    for (var m = 0; m < 6 && comp.parentElement; m++) {
      comp = comp.parentElement;
      if (comp.querySelectorAll('button,[role="button"]').length >= 1 && m >= 1) break;
    }
    budget = 150;
    skel(comp, 0, 10, true);
    out.push('');
  }

  out.push('== 画面上のボタン一覧（aria-label等）==');
  var bs = document.querySelectorAll('button,[role="button"]');
  var count = 0;
  for (var b = 0; b < bs.length && count < 60; b++) {
    if (!visible(bs[b])) continue;
    count++;
    out.push(openTag(bs[b]) + ' "' + norm(bs[b].innerText).slice(0, 20) + '"');
  }
  out.push('');

  out.push('== 会話部分の骨組み（末尾側）==');
  // 縦にスクロールできる一番大きい領域を会話の一覧とみなす。
  var best = null, bestArea = 0;
  var cands = document.querySelectorAll('main,div,section,ul,ol');
  for (var c = 0; c < cands.length; c++) {
    var e = cands[c];
    if (e.scrollHeight <= e.clientHeight + 20) continue;
    var oy = getComputedStyle(e).overflowY;
    if (oy !== 'auto' && oy !== 'scroll') continue;
    if (input && e.contains(input) && e !== document.body) {
      // 入力欄ごと包む領域は広すぎるので、他に候補がなければ使う。
      if (best) continue;
    }
    var area = e.clientWidth * e.clientHeight;
    if (area > bestArea) { best = e; bestArea = area; }
  }
  if (!best) {
    best = document.querySelector('main') || document.body;
    out.push('(スクロール領域が特定できないため ' + best.tagName.toLowerCase() + ' を対象にします)');
  }
  var up = best;
  for (var u = 0; u < 3 && up; u++) { out.push('container^' + u + ': ' + openTag(up)); up = up.parentElement; }
  // 子が1つだけの入れ子は掘り下げ、複数の子を持つ階層を一覧として扱う。
  var listEl = best;
  for (var g = 0; g < 8 && listEl.children.length === 1; g++) {
    listEl = listEl.children[0];
    out.push('  (単独の子) ' + openTag(listEl));
  }
  out.push('list: ' + openTag(listEl) + ' children=' + listEl.children.length);
  var start = Math.max(0, listEl.children.length - 4);
  for (var n = start; n < listEl.children.length; n++) {
    out.push('--- child ' + n + ' ---');
    budget = 120;
    skel(listEl.children[n], 0, 14, false);
  }
  return out.join('\n');
})
""".trimIndent()
}
