/*
 * AuraASL 扩展桥 runner：在隔离世界 document-start 注入。
 * 只负责 API 请求/回复与运行 native 下发的扩展代码包（shim + content/background 脚本）。
 */
(function () {
  if (window.__auraRunner) return;
  window.__auraRunner = true;
  var nat = window.auraNative;
  if (!nat) return;
  var pending = {};
  var nextId = 1;

  window.__auraNativeCall = function (extId, method, args) {
    return new Promise(function (resolve, reject) {
      var id = nextId++;
      pending[id] = { resolve: resolve, reject: reject };
      try {
        nat.postMessage(JSON.stringify({ type: 'api', id: id, ext: extId, method: method, args: args || {} }));
      } catch (e) {
        delete pending[id];
        reject(e);
      }
    });
  };

  function handleMessage(raw) {
    var msg;
    try {
      var data = (raw && typeof raw === 'object' && 'data' in raw) ? raw.data : raw;
      msg = JSON.parse(data);
    } catch (e) { return; }
    if (!msg || !msg.type) return;
    if (msg.type === 'apiReply') {
      var p = pending[msg.id];
      if (!p) return;
      delete pending[msg.id];
      if (msg.ok) p.resolve(msg.result === undefined ? null : msg.result);
      else p.reject(new Error(msg.error || 'native error'));
    } else if (msg.type === 'eval') {
      try {
        (0, eval)(msg.code + '\n//# sourceURL=' + String(msg.name || 'aura-extension') + '.js');
      } catch (e) {
        console.error('[AuraASL extension] ' + String(msg.name || '') + ': ' + (e && e.stack ? e.stack : e));
      }
    } else if (msg.type === 'deliver') {
      if (typeof window.__auraDispatch === 'function') {
        window.__auraDispatch(msg.extId, msg.message, msg.token, msg.sender);
      }
    } else if (msg.type === 'event') {
      if (typeof window.__auraDispatchEvent === 'function') {
        window.__auraDispatchEvent(msg.extId, msg.event, msg.data);
      }
    }
  }

  try {
    nat.onmessage = function (event) { handleMessage(event); };
  } catch (e) {
    // 某些 WebView 版本只支持 addEventListener 风格
    nat.addEventListener('message', function (event) { handleMessage(event); });
  }

  nat.postMessage(JSON.stringify({
    type: 'hello',
    url: String(location.href),
    top: window === window.top
  }));
})();
