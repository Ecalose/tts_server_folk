package com.github.jing332.script.simple

import com.github.jing332.script.runtime.Environment
import com.github.jing332.script.runtime.RhinoScriptRuntime
import com.github.jing332.script.simple.ext.JsExtensions
import com.github.jing332.script.withRhinoContext

class CompatScriptRuntime(val ttsrv: JsExtensions) :
    RhinoScriptRuntime(
        environment = Environment(
            JsExtensions.scriptBaseDir(ttsrv.context).absolutePath,
            ttsrv.engineId
        )
    ) {
    override fun init() {
        super.init()
        globalScope.defineGetter("ttsrv", ::ttsrv)
        // 兼容 J阅读/其他 APP 插件脚本常用的全局对象，避免 "xxx is not defined"
        withRhinoContext { cx ->
            cx.evaluateString(globalScope, COMPAT_SHIM, "ttsrv-compat-shim", 1, null)
        }
    }

    companion object {
        private const val COMPAT_SHIM = """
if (typeof globalThis === 'undefined') { var globalThis = this; }
if (typeof window === 'undefined') { var window = globalThis; }
if (typeof self === 'undefined') { var self = globalThis; }
if (typeof global === 'undefined') { var global = globalThis; }
if (typeof android === 'undefined') { var android = Packages.android; }

if (typeof atob === 'undefined') {
  var atob = function(value) {
    return new java.lang.String(
      Packages.android.util.Base64.decode(String(value), Packages.android.util.Base64.DEFAULT),
      'UTF-8'
    );
  };
}
if (typeof btoa === 'undefined') {
  var btoa = function(value) {
    return Packages.android.util.Base64.encodeToString(
      new java.lang.String(String(value)).getBytes('UTF-8'),
      Packages.android.util.Base64.NO_WRAP
    );
  };
}
if (typeof Object.keys !== 'function') {
  Object.keys = function(obj) {
    var out = [];
    for (var k in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, k)) out.push(k);
    }
    return out;
  };
}
if (typeof Object.values !== 'function') {
  Object.values = function(obj) {
    var keys = Object.keys(obj), out = [];
    for (var i = 0; i < keys.length; i++) out.push(obj[keys[i]]);
    return out;
  };
}
if (typeof Object.entries !== 'function') {
  Object.entries = function(obj) {
    var keys = Object.keys(obj), out = [];
    for (var i = 0; i < keys.length; i++) out.push([keys[i], obj[keys[i]]]);
    return out;
  };
}
if (typeof logger !== 'undefined') {
  if (typeof logger.info !== 'function') logger.info = logger.i;
  if (typeof logger.debug !== 'function') logger.debug = logger.d;
  if (typeof logger.warn !== 'function') logger.warn = logger.w;
}
"""
    }
}
