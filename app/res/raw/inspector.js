(function () {
  if (window.__nimInsp) return;
  var nodes = [];          // nid -> элемент (заполняется при dump и при выборе)
  var hl = null;           // рамка подсветки
  var picking = false;
  var MAXN = 2500;
  var MAXDEPTH = 40;

  function label(el) {
    var s = el.tagName.toLowerCase();
    if (el.id) s += '#' + el.id;
    if (el.classList && el.classList.length) {
      s += '.' + Array.prototype.slice.call(el.classList, 0, 3).join('.');
    }
    return s;
  }

  function selector(el) {
    var parts = [];
    var e = el;
    while (e && e.nodeType === 1 && parts.length < 12) {
      var p = e.tagName.toLowerCase();
      if (e.id) { p += '#' + CSS.escape(e.id); parts.unshift(p); break; }
      var i = 1, s = e;
      while ((s = s.previousElementSibling)) i++;
      p += ':nth-child(' + i + ')';
      parts.unshift(p);
      e = e.parentElement;
    }
    return parts.join(' > ');
  }

  function isOurs(el) { return el === hl || (el && el.id === '__nim_hl'); }

  function dump() {
    nodes = [];
    var count = 0;
    var truncated = false;
    function walk(el, depth) {
      if (isOurs(el)) return null;
      if (count >= MAXN) { truncated = true; return null; }
      if (depth > MAXDEPTH) { truncated = true; return null; }
      var nid = nodes.length;
      nodes.push(el);
      count++;
      var kids = [];
      for (var c = el.firstElementChild; c; c = c.nextElementSibling) {
        var k = walk(c, depth + 1);
        if (k) kids.push(k);
      }
      var txt = '';
      for (var n = el.firstChild; n; n = n.nextSibling) {
        if (n.nodeType === 3) {
          var t = n.nodeValue.replace(/\s+/g, ' ').trim();
          if (t) { txt = t.slice(0, 60); break; }
        }
      }
      return { n: nid, t: el.tagName.toLowerCase(), l: label(el), x: txt, c: kids, d: depth };
    }
    var root = walk(document.documentElement, 0);
    return JSON.stringify({ tree: root, total: count, truncated: truncated });
  }

  function details(nid) {
    var el = nodes[nid];
    if (!el || !el.isConnected) {
      return JSON.stringify({ error: 'Элемент уже не на странице. Обновите дерево.' });
    }
    var r = el.getBoundingClientRect();
    var cs = getComputedStyle(el);
    var props = ['display', 'position', 'width', 'height', 'margin', 'padding', 'color',
      'background-color', 'font-family', 'font-size', 'font-weight', 'line-height',
      'border', 'border-radius', 'opacity', 'z-index', 'overflow', 'visibility'];
    var styles = [];
    for (var i = 0; i < props.length; i++) styles.push([props[i], cs.getPropertyValue(props[i])]);
    var attrs = [];
    for (var a = 0; a < el.attributes.length && attrs.length < 30; a++) {
      var v = el.attributes[a].value;
      attrs.push([el.attributes[a].name, v.length > 200 ? v.slice(0, 200) + '…' : v]);
    }
    var html = el.outerHTML || '';
    if (html.length > 4000) html = html.slice(0, 4000) + '…';
    return JSON.stringify({
      n: nid, tag: label(el), selector: selector(el),
      rect: [Math.round(r.left), Math.round(r.top), Math.round(r.width), Math.round(r.height)],
      attrs: attrs, styles: styles, html: html
    });
  }

  function highlight(nid) {
    if (!hl) {
      hl = document.createElement('div');
      hl.id = '__nim_hl';
      hl.style.cssText = 'position:fixed;pointer-events:none;z-index:2147483647;' +
        'background:rgba(250,62,30,.25);outline:1px solid #FA3E1E;display:none;';
      (document.body || document.documentElement).appendChild(hl);
    }
    var el = nodes[nid];
    if (!el || !el.isConnected) { hl.style.display = 'none'; return; }
    var r = el.getBoundingClientRect();
    hl.style.display = 'block';
    hl.style.left = r.left + 'px';
    hl.style.top = r.top + 'px';
    hl.style.width = r.width + 'px';
    hl.style.height = r.height + 'px';
  }

  function onPick(e) {
    if (!picking) return;
    e.preventDefault();
    e.stopPropagation();
    var el = e.target;
    if (!el || isOurs(el)) return;
    var nid = nodes.indexOf(el);
    if (nid < 0) { nid = nodes.length; nodes.push(el); }
    console.log('nimbus-insp|pick|' + nid);
  }

  function pick(on) {
    picking = !!on;
    if (picking) {
      document.addEventListener('click', onPick, true);
    } else {
      document.removeEventListener('click', onPick, true);
    }
    if (document.documentElement) {
      document.documentElement.style.cursor = picking ? 'crosshair' : '';
    }
  }

  window.__nimInsp = { dump: dump, details: details, highlight: highlight, pick: pick };
})();
