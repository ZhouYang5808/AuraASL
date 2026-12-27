/*
 * AuraASL 浏览器扩展兼容层 —— 隔离世界 JS shim（chrome.* / browser.* 基础 API）。
 * 由原生侧注入的 runner 在隔离世界内加载；扩展代码无法直接接触 auraNative 桥对象。
 */
if (!window.__auraExtInstall) {
  (function () {
    var registry = {};
    window.__auraExtRegistry = registry;

    function clone(v) {
      if (v === undefined) return undefined;
      try { return JSON.parse(JSON.stringify(v)); } catch (e) { return null; }
    }

    function Event() { this.listeners = []; }
    Event.prototype.addListener = function (fn) {
      if (typeof fn === 'function' && this.listeners.indexOf(fn) < 0) this.listeners.push(fn);
    };
    Event.prototype.removeListener = function (fn) {
      var i = this.listeners.indexOf(fn);
      if (i >= 0) this.listeners.splice(i, 1);
    };
    Event.prototype.hasListener = function (fn) { return this.listeners.indexOf(fn) >= 0; };
    Event.prototype.dispatch = function () {
      var args = Array.prototype.slice.call(arguments);
      this.listeners.slice().forEach(function (fn) {
        try { fn.apply(null, args); } catch (e) { console.error('[AuraASL ext] listener error:', e); }
      });
    };

    window.__auraExtInstall = function (extId, manifest, i18nMessages) {
      if (registry[extId]) return registry[extId].chrome;
      manifest = manifest || {};
      i18nMessages = i18nMessages || {};

      var state = {
        chrome: null,
        onMessage: new Event(),
        onInstalled: new Event(),
        onStartup: new Event(),
        storageChanged: new Event(),
        events: {}
      };
      registry[extId] = state;

      var chrome;
      function lastErrorState() {
        return { value: undefined };
      }
      var lastError = lastErrorState();

      function call(method, args) {
        if (typeof window.__auraNativeCall !== 'function') {
          return Promise.reject(new Error('AuraASL native bridge unavailable'));
        }
        return window.__auraNativeCall(extId, method, args || {});
      }

      function finish(promise, cb) {
        if (typeof cb === 'function') {
          promise.then(function (r) {
            lastError.value = undefined;
            if (chrome) chrome.runtime.lastError = undefined;
            cb(r === undefined ? undefined : r);
          }, function (e) {
            var msg = e && e.message ? e.message : String(e);
            lastError.value = { message: msg };
            if (chrome) chrome.runtime.lastError = { message: msg };
            cb(undefined);
          });
          return undefined;
        }
        return promise;
      }

      function emitStorage(changesJson, area) {
        if (!changesJson || changesJson === '{}') return;
        try {
          var changes = JSON.parse(changesJson);
          if (changes && Object.keys(changes).length) state.storageChanged.dispatch(changes, area || 'local');
        } catch (e) { /* ignore */ }
      }

      function makeStorage(area) {
        function setImpl(items, cb) {
          var p = call('storage.set', { area: area, items: items }).then(function (res) {
            if (res && typeof res.changes === 'string') emitStorage(res.changes, area);
            return undefined;
          });
          return finish(p, cb);
        }
        function removeImpl(keys, cb) {
          var p = call('storage.remove', { area: area, keys: keys }).then(function (res) {
            if (res && typeof res.changes === 'string') emitStorage(res.changes, area);
            return undefined;
          });
          return finish(p, cb);
        }
        function clearImpl(cb) {
          var p = call('storage.clear', { area: area }).then(function (res) {
            if (res && typeof res.changes === 'string') emitStorage(res.changes, area);
            return undefined;
          });
          return finish(p, cb);
        }
        return {
          get: function (keys, cb) {
            if (typeof keys === 'function') { cb = keys; keys = null; }
            return finish(call('storage.get', { area: area, keys: keys === undefined ? null : keys }), cb);
          },
          set: setImpl,
          remove: removeImpl,
          clear: clearImpl
        };
      }

      function getURL(path) {
        return 'https://aura-extension.invalid/' + extId + '/' + String(path == null ? '' : path).replace(/^\/+/, '');
      }

      function sendMessageImpl(message, cb) {
        var sender = { url: String(location.href), origin: String(location.origin) };
        return finish(call('runtime.sendMessage', { message: message, sender: sender }), cb);
      }

      function makeRuntime() {
        var rt = {
          id: extId,
          lastError: undefined,
          onMessage: state.onMessage,
          onInstalled: state.onInstalled,
          onStartup: state.onStartup,
          onSuspend: new Event(),
          getManifest: function () { return clone(manifest); },
          getURL: getURL,
          sendMessage: function (a, b, c, d) {
            var message = a, cb;
            if (typeof a === 'string' && a === extId && arguments.length > 1 && typeof b !== 'function') {
              message = b;
              cb = typeof d === 'function' ? d : (typeof c === 'function' ? c : undefined);
            } else {
              cb = typeof b === 'function' ? b : (typeof c === 'function' ? c : undefined);
            }
            return sendMessageImpl(message, cb);
          },
          openOptionsPage: function (cb) {
            var page = manifest.options_page || (manifest.options_ui && manifest.options_ui.page);
            if (!page) return finish(Promise.resolve(undefined), cb);
            return finish(call('tabs.create', { url: getURL(page) }).then(function () { return undefined; }), cb);
          },
          getPlatformInfo: function (cb) {
            return finish(Promise.resolve({ os: 'android', arch: 'arm64', nacl_arch: 'arm64' }), cb);
          }
        };
        return rt;
      }

      function i18nGetMessage(name, substitutions) {
        var entry = i18nMessages[String(name).toLowerCase()];
        if (entry === undefined || entry === null) return '';
        var s = String(entry);
        if (substitutions !== undefined) {
          var subs = Array.isArray(substitutions) ? substitutions : [substitutions];
          for (var i = 0; i < subs.length; i++) {
            s = s.split('$' + (i + 1)).join(String(subs[i]));
          }
        }
        return s.split('$$').join('$');
      }

      function makeTabs() {
        return {
          query: function (q, cb) {
            if (typeof q === 'function') { cb = q; q = {}; }
            return finish(call('tabs.query', q || {}), cb);
          },
          get: function (id, cb) { return finish(call('tabs.get', { id: id }), cb); },
          create: function (props, cb) { return finish(call('tabs.create', props || {}), cb); },
          update: function (id, props, cb) { return finish(call('tabs.update', { id: id, props: props || {} }), cb); },
          sendMessage: function (tabId, message, cb) {
            if (typeof message === 'function') { cb = message; message = undefined; }
            return finish(call('tabs.sendMessage', { tabId: tabId, message: message }), cb);
          }
        };
      }

      function makeAction() {
        function simple(method) {
          return function (details, cb) {
            if (typeof details === 'function') { cb = details; details = {}; }
            return finish(call('action.' + method, details || {}), cb);
          };
        }
        return {
          setTitle: simple('setTitle'),
          setBadgeText: simple('setBadgeText'),
          setBadgeBackgroundColor: simple('setBadgeBackgroundColor'),
          setIcon: simple('setIcon'),
          onClicked: new Event()
        };
      }

      function makePermissions() {
        var declared = [].concat(manifest.permissions || [], manifest.host_permissions || [],
          manifest.optional_permissions || []);
        return {
          contains: function (perms, cb) {
            var list = Array.isArray(perms) ? perms : [perms];
            var all = list.every(function (p) { return declared.indexOf(p) >= 0 || p === 'storage'; });
            return finish(Promise.resolve(all), cb);
          },
          request: function (perms, cb) { return finish(call('permissions.request', { permissions: perms }), cb); },
          remove: function (perms, cb) { return finish(Promise.resolve(true), cb); }
        };
      }

      chrome = {
        runtime: makeRuntime(),
        storage: {
          local: makeStorage('local'),
          sync: makeStorage('sync'),
          session: makeStorage('session'),
          onChanged: state.storageChanged
        },
        tabs: makeTabs(),
        action: makeAction(),
        browserAction: makeAction(),
        i18n: {
          getMessage: i18nGetMessage,
          getUILanguage: function () { return 'zh-CN'; },
          getAcceptLanguages: function (cb) { return finish(Promise.resolve(['zh-CN', 'zh', 'en']), cb); }
        },
        permissions: makePermissions(),
        scripting: {
          executeScript: function () {
            return finish(Promise.reject(new Error('scripting.executeScript 暂不支持（AuraASL 1.1）')));
          },
          insertCSS: function () {
            return finish(Promise.reject(new Error('scripting.insertCSS 暂不支持（AuraASL 1.1）')));
          }
        }
      };
      state.chrome = chrome;
      return chrome;
    };

    function dispatchMessage(extId, message, token, rawSender) {
      var state = registry[extId];
      if (!state) {
        if (window.__auraNativeCall) {
          window.__auraNativeCall(extId, 'runtime.respond', { token: token, noReceiver: true }).catch(function () {});
        }
        return;
      }
      var listeners = state.onMessage.listeners.slice();
      if (!listeners.length) {
        if (window.__auraNativeCall) {
          window.__auraNativeCall(extId, 'runtime.respond', { token: token, noReceiver: true }).catch(function () {});
        }
        return;
      }
      var sender = { id: extId };
      if (rawSender && typeof rawSender === 'object') {
        sender.url = typeof rawSender.url === 'string' ? rawSender.url : '';
        sender.origin = typeof rawSender.origin === 'string' ? rawSender.origin : '';
      } else {
        sender.url = String(location.href);
        sender.origin = String(location.origin);
      }
      // 来自内容脚本的消息带 tab 信息；扩展自己的页面（aura-extension.invalid）不算标签页
      if (sender.url && sender.url.indexOf('https://aura-extension.invalid') !== 0) {
        sender.tab = { id: 1, index: 0, windowId: 1, active: true, url: sender.url, title: '' };
        sender.frameId = 0;
      }
      var responded = false;
      function sendResponse(resp) {
        if (responded) return;
        responded = true;
        var value;
        try { value = resp === undefined ? null : JSON.parse(JSON.stringify(resp)); }
        catch (e) { value = null; }
        window.__auraNativeCall(extId, 'runtime.respond', { token: token, response: value }).catch(function () {});
      }
      var keepOpen = false;
      for (var i = 0; i < listeners.length; i++) {
        try {
          var ret = listeners[i](clone(message), sender, sendResponse);
          if (ret === true) keepOpen = true;
        } catch (e) {
          console.error('[AuraASL ext] onMessage handler error:', e);
        }
      }
      if (!keepOpen && !responded) sendResponse(undefined);
    }

    function dispatchEvent(extId, eventName, data) {
      var state = registry[extId];
      if (!state) return;
      var ev = state.events[eventName];
      if (!ev) ev = state[eventName];
      if (ev && typeof ev.dispatch === 'function') ev.dispatch(data);
    }

    window.__auraDispatch = dispatchMessage;
    window.__auraDispatchEvent = dispatchEvent;
  })();
}
