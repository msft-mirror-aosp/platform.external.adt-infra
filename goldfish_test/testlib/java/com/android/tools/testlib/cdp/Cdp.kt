/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.tools.testlib.cdp

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/** Minimal Chrome DevTools Protocol client using the JDK WebSocket. */
class Cdp
private constructor(
  private val ws: WebSocket,
  private val pending: ConcurrentHashMap<Int, CompletableFuture<JSONObject>>,
) : AutoCloseable {
  private val ids = AtomicInteger()

  fun call(method: String, params: JSONObject = JSONObject(), timeoutSec: Long = 10): JSONObject {
    val id = ids.incrementAndGet()
    val future = CompletableFuture<JSONObject>()
    pending[id] = future
    try {
      val msg = JSONObject().put("id", id).put("method", method).put("params", params).toString()
      synchronized(ws) {
        ws.sendText(msg, true).get(timeoutSec, TimeUnit.SECONDS)
      }
      val resp = future.get(timeoutSec, TimeUnit.SECONDS)
      if (resp.has("error")) throw IllegalStateException("CDP $method failed: ${resp.get("error")}")
      return resp
    } finally {
      pending.remove(id)
    }
  }

  fun eval(expr: String): Any? {
    val result =
      call("Runtime.evaluate", JSONObject().put("expression", expr).put("returnByValue", true))
        .getJSONObject("result")
        .getJSONObject("result")
    return if (result.has("value")) result.get("value") else null
  }

  override fun close() {
    synchronized(ws) {
      ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
    }
  }

  companion object {
    /**
     * Rebuilds [rawWsUrl] against `127.0.0.1:[port]` because Chrome on Android, reached through
     * `adb forward`, may report it without a host.
     */
    fun rebuildWsUrl(rawWsUrl: String, port: Int): String {
      val uri = URI(rawWsUrl)
      val query = uri.rawQuery?.let { "?$it" } ?: ""
      return "ws://127.0.0.1:$port${uri.rawPath}$query"
    }

    /**
     * Polls `http://127.0.0.1:[port]/json/list` until a DevTools target matching [isTarget]
     * appears, and returns its WebSocket debugger URL rewritten to `127.0.0.1:[port]`.
     */
    fun fetchWsUrl(
      port: Int,
      timeoutMs: Long = 60_000,
      http: HttpClient = HttpClient.newHttpClient(),
      isTarget: (JSONObject) -> Boolean = { it.optString("type") == "page" },
    ): String {
      val end = System.currentTimeMillis() + timeoutMs
      var wsUrl: String? = null
      while (wsUrl == null) {
        wsUrl =
          runCatching {
              val body =
                http
                  .send(
                    HttpRequest.newBuilder(URI("http://127.0.0.1:$port/json/list")).build(),
                    HttpResponse.BodyHandlers.ofString(),
                  )
                  .body()
              val targets = JSONArray(body)
              val target =
                (0 until targets.length())
                  .map { targets.getJSONObject(it) }
                  .first { isTarget(it) }
              rebuildWsUrl(target.getString("webSocketDebuggerUrl"), port)
            }
            .getOrNull()
        if (wsUrl != null || System.currentTimeMillis() >= end) break
        Thread.sleep(500)
      }
      return requireNotNull(wsUrl) { "CDP endpoint on port $port never came up" }
    }

    /**
     * Connects to the first DevTools target on 127.0.0.1:[port] that matches [isTarget] (by default
     * the first page). The target's webSocketDebuggerUrl is rebuilt against 127.0.0.1:[port] because
     * Chrome on Android, reached through `adb forward`, may report it without a host.
     */
    fun connect(
      port: Int,
      timeoutMs: Long = 60_000,
      isTarget: (JSONObject) -> Boolean = { it.optString("type") == "page" },
    ): Cdp {
      val http = HttpClient.newHttpClient()
      val wsUrl = fetchWsUrl(port, timeoutMs, http, isTarget)

      val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
      val listener =
        object : WebSocket.Listener {
          private val buf = StringBuilder()

          override fun onText(w: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buf.append(data)
            if (last) {
              val payload = buf.toString()
              buf.setLength(0)
              val msg = JSONObject(payload)
              if (msg.has("id")) pending.remove(msg.getInt("id"))?.complete(msg)
            }
            w.request(1)
            return null
          }

          override fun onError(w: WebSocket, error: Throwable) {
            pending.values.forEach { it.completeExceptionally(error) }
          }

          override fun onClose(w: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            val err = IllegalStateException("CDP WebSocket closed ($statusCode): $reason")
            pending.values.forEach { it.completeExceptionally(err) }
            return null
          }
        }
      val ws =
        http
          .newWebSocketBuilder()
          .buildAsync(URI(wsUrl), listener)
          .get(10, TimeUnit.SECONDS)
      return Cdp(ws, pending)
    }
  }
}
