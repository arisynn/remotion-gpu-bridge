package com.remotion.gpubridge.capture

import com.remotion.gpubridge.model.RenderRequest
import org.json.JSONObject

/**
 * Generates JavaScript bootstrap and deterministic frame-stepping scripts injected into
 * WebView pages so both Remotion bundles and arbitrary HTML/Canvas/WebGL scenes synchronize
 * cleanly with Android's GPU encoder loop.
 */
object JsBridgeScript {

    const val JS_INTERFACE_NAME = "AndroidGpuBridge"

    fun buildBootstrapScript(config: RenderRequest): String {
        val compIdJson = JSONObject.quote(config.compositionId)
        val width = config.width
        val height = config.height
        val fps = config.fps
        val startFrame = config.startFrame
        val totalFrames = config.totalFrames

        return """
            (function() {
              try {
                if (window.__REMOTION_GPU_BRIDGE__ && window.__REMOTION_GPU_BRIDGE__.__installed) {
                  if (typeof window.__REMOTION_GPU_BRIDGE__.init === 'function') {
                    window.__REMOTION_GPU_BRIDGE__.init({
                      compositionId: $compIdJson,
                      width: $width,
                      height: $height,
                      fps: $fps,
                      totalFrames: $totalFrames,
                      mode: 'render'
                    });
                  }
                  return;
                }

                if (!window.__REMOTION_GL_CONTEXTS__) {
                  window.__REMOTION_GL_CONTEXTS__ = [];
                  var origGetContext = HTMLCanvasElement.prototype.getContext;
                  if (origGetContext && !origGetContext.__remotionWrapped) {
                    var wrappedGetContext = function(type) {
                      var ctx = origGetContext.apply(this, arguments);
                      if (ctx && (type === 'webgl' || type === 'webgl2' || type === 'experimental-webgl')) {
                        if (window.__REMOTION_GL_CONTEXTS__.indexOf(ctx) === -1) {
                          window.__REMOTION_GL_CONTEXTS__.push(ctx);
                        }
                      }
                      return ctx;
                    };
                    wrappedGetContext.__remotionWrapped = true;
                    HTMLCanvasElement.prototype.getContext = wrappedGetContext;
                  }
                }

                var existing = window.__REMOTION_GPU_BRIDGE__ || {};
                var pendingDelays = new Map();
                var nextHandle = 1;
                var delayWaiters = [];

                function resolveDelayWaitersIfIdle() {
                  if (pendingDelays.size === 0 && delayWaiters.length > 0) {
                    var copy = delayWaiters.splice(0, delayWaiters.length);
                    for (var i = 0; i < copy.length; i++) {
                      try { copy[i](); } catch (e) {}
                    }
                  }
                }

                function waitForPendingDelays() {
                  if (pendingDelays.size === 0) return Promise.resolve();
                  return new Promise(function(resolve) {
                    delayWaiters.push(resolve);
                  });
                }

                function waitDoubleRaf() {
                  return new Promise(function(resolve) {
                    requestAnimationFrame(function() {
                      requestAnimationFrame(function() {
                        resolve();
                      });
                    });
                  });
                }

                function waitForImages() {
                  var imgs = Array.prototype.slice.call(document.images || []);
                  var promises = [];
                  for (var i = 0; i < imgs.length; i++) {
                    var img = imgs[i];
                    if (!img || !img.src) continue;
                    if (typeof img.decode === 'function') {
                      promises.push(img.decode().catch(function() {}));
                    } else if (!img.complete) {
                      promises.push(new Promise(function(resolve) {
                        img.addEventListener('load', resolve, { once: true });
                        img.addEventListener('error', resolve, { once: true });
                      }));
                    }
                  }
                  return Promise.all(promises);
                }

                function flushWebGlContexts() {
                  var contexts = window.__REMOTION_GL_CONTEXTS__ || [];
                  var flushed = 0;
                  for (var i = 0; i < contexts.length; i++) {
                    try {
                      var gl = contexts[i];
                      if (gl && typeof gl.isContextLost === 'function' && !gl.isContextLost()) {
                        if (typeof gl.finish === 'function') {
                          gl.finish();
                          flushed++;
                        }
                      }
                    } catch (e) {}
                  }
                  return flushed;
                }

                var bridge = {
                  version: '1.0.0',
                  config: {
                    compositionId: $compIdJson,
                    width: $width,
                    height: $height,
                    fps: $fps,
                    startFrame: $startFrame,
                    totalFrames: $totalFrames
                  },
                  onSeek: typeof existing.onSeek === 'function' ? existing.onSeek : null,
                  delayRender: function(label) {
                    var handle = nextHandle++;
                    pendingDelays.set(handle, label || ('delay_' + handle));
                    return handle;
                  },
                  continueRender: function(handle) {
                    pendingDelays.delete(handle);
                    resolveDelayWaitersIfIdle();
                  },
                  cancelRender: function(err) {
                    pendingDelays.clear();
                    resolveDelayWaitersIfIdle();
                    if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onError) {
                      window.$JS_INTERFACE_NAME.onError(String(err || 'Render cancelled by page'));
                    }
                  },
                  setFrame: async function(frameIndex) {
                    var t0 = performance.now();
                    try {
                      window.__REMOTION_FRAME__ = frameIndex;
                      if (document.documentElement) {
                        document.documentElement.dataset.remotionFrame = String(frameIndex);
                      }

                      if (typeof bridge.onSeek === 'function') {
                        await Promise.resolve(bridge.onSeek(frameIndex, bridge.config));
                      } else if (typeof window.remotion_setFrame === 'function') {
                        await Promise.resolve(window.remotion_setFrame(frameIndex, $compIdJson, 0));
                      } else if (typeof existing.setFrame === 'function' && existing.setFrame !== bridge.setFrame) {
                        await Promise.resolve(existing.setFrame(frameIndex));
                      }

                      window.dispatchEvent(new CustomEvent('remotion:frame', {
                        detail: {
                          frame: frameIndex,
                          fps: $fps,
                          width: $width,
                          height: $height
                        }
                      }));

                      await waitForPendingDelays();
                      if (document.fonts && document.fonts.ready) {
                        await document.fonts.ready.catch(function() {});
                      }
                      await waitForImages();
                      await waitForPendingDelays();
                      var glFlushed = flushWebGlContexts();
                      await waitDoubleRaf();

                      var stats = {
                        frame: frameIndex,
                        renderMs: Math.round((performance.now() - t0) * 100) / 100,
                        glFlushed: glFlushed,
                        pendingDelays: pendingDelays.size
                      };
                      if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onFrameReady) {
                        window.$JS_INTERFACE_NAME.onFrameReady(frameIndex, JSON.stringify(stats));
                      }
                    } catch (err) {
                      if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onError) {
                        window.$JS_INTERFACE_NAME.onError('Frame ' + frameIndex + ' error: ' + String(err && err.message ? err.message : err));
                      }
                    }
                  },
                  notifyReady: async function() {
                    try {
                      if (document.fonts && document.fonts.ready) {
                        await document.fonts.ready.catch(function() {});
                      }
                      await waitForPendingDelays();
                      await waitDoubleRaf();
                      var meta = {
                        ready: true,
                        title: document.title || '',
                        href: location.href || '',
                        hasRemotionSetFrame: typeof window.remotion_setFrame === 'function',
                        hasCustomOnSeek: typeof bridge.onSeek === 'function'
                      };
                      if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onBridgeReady) {
                        window.$JS_INTERFACE_NAME.onBridgeReady(JSON.stringify(meta));
                      }
                    } catch (err) {
                      if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onError) {
                        window.$JS_INTERFACE_NAME.onError('Bridge ready error: ' + String(err));
                      }
                    }
                  }
                };
                bridge.seekFrame = bridge.setFrame;

                window.__REMOTION_GPU_BRIDGE__ = bridge;

                if (typeof window.remotion_delayRender !== 'function') {
                  window.remotion_delayRender = bridge.delayRender;
                }
                if (typeof window.remotion_continueRender !== 'function') {
                  window.remotion_continueRender = bridge.continueRender;
                }

                bridge.notifyReady();
              } catch (outerErr) {
                if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onError) {
                  window.$JS_INTERFACE_NAME.onError('Bootstrap error: ' + String(outerErr));
                }
              }
            })();
        """.trimIndent()
    }

    fun buildSeekFrameScript(frameIndex: Int, fastPreview: Boolean = false): String {
        val optsArg = if (fastPreview) "{ fastPreview: true }" else "{}"
        return """
            (function() {
              var b = window.__REMOTION_GPU_BRIDGE__;
              if (b && typeof b.seekFrame === 'function') {
                b.seekFrame($frameIndex, $optsArg);
              } else if (b && typeof b.setFrame === 'function') {
                b.setFrame($frameIndex);
              } else if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onError) {
                window.$JS_INTERFACE_NAME.onError('Bridge not initialized when seeking frame $frameIndex');
              }
            })();
        """.trimIndent()
    }
}
