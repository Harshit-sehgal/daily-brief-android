package com.example.data.api

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Measurement only: Notion's answers without Notion. No request leaves the device. */
object BenchNotion : Interceptor {
  @Volatile var perCallMs = 0L
  @Volatile var stalled = false
  @Volatile var pages = 5
  val calls = AtomicInteger()

  override fun intercept(chain: Interceptor.Chain): Response {
    calls.incrementAndGet()
    if (stalled) {
      // The app's own read timeout, on a connection that is up but never answers.
      Thread.sleep(chain.readTimeoutMillis().toLong())
      throw SocketTimeoutException("timeout")
    }
    Thread.sleep(perCallMs)
    val path = chain.request().url.encodedPath
    val body =
      if (path.contains("/databases/")) """{"data_sources":[{"id":"source"}]}"""
      else {
        val sent = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        val page = Regex("\"start_cursor\":\"(\\d+)\"").find(sent)?.groupValues?.get(1)?.toInt() ?: 0
        val rows = (0 until 100).joinToString(",") { i ->
          val n = page * 100 + i
          """{"object":"page","id":"p$n","properties":{"Name":{"type":"title","title":[{"plain_text":"Notion row $n"}]},"Date":{"type":"date","date":{"start":"2027-0${1 + n % 9}-1${n % 10}T10:00:00Z","end":null}}}}"""
        }
        val more = page + 1 < pages
        """{"results":[$rows],"has_more":$more,"next_cursor":${if (more) "\"${page + 1}\"" else "null"}}"""
      }
    return Response.Builder()
      .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
      .body(body.toResponseBody("application/json".toMediaType())).build()
  }
}
