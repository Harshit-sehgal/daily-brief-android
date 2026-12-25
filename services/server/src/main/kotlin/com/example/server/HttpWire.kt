package com.example.server

import com.example.contract.PlannerApi
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.condition
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.matchContentType
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.request.acceptEncodingItems
import io.ktor.server.request.path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

/**
 * The contract's JSON without its indentation. [PlannerApi.json] is pretty-printed so the
 * golden files stay reviewable, but on the wire the whitespace is most of a task list. It is
 * derived from the contract's instance so every other setting stays the contract's own.
 */
@OptIn(ExperimentalSerializationApi::class) // prettyPrintIndent
internal val HttpJson: Json =
  Json(PlannerApi.json) {
    prettyPrint = false
    // kotlinx-serialization refuses a custom indent when pretty printing is off, and the
    // contract sets one, so it has to go back to the library's default.
    prettyPrintIndent = "    "
  }

/** Below about one network packet, gzip spends CPU and headers without saving a round trip. */
internal const val MIN_COMPRESSED_BYTES = 1024L

/**
 * Gzip for JSON responses. It lives in the server rather than in the proxy so that every way of
 * reaching the API gets it: Caddy, the web app's same-origin rewrite, and the phone.
 */
internal fun Application.installResponseCompression() {
  install(Compression) {
    // The plugin's default also inflates request bodies, which would let a few kilobytes sent
    // to the server become gigabytes in its memory. Requests stay exactly as they were.
    mode = CompressionConfig.Mode.CompressResponse
    gzip {
      minimumSize(MIN_COMPRESSED_BYTES)
      matchContentType(ContentType.Application.Json)
      condition { acceptsGzip() && !carriesCredentials() }
    }
  }
}

/** Ktor offers a coding even to a client that refused it by name with `q=0`, so that is checked here. */
private fun ApplicationCall.acceptsGzip(): Boolean {
  val codings = request.acceptEncodingItems()
  val gzip = codings.firstOrNull { it.value == "gzip" } ?: codings.firstOrNull { it.value == "*" }
  return gzip != null && gzip.quality > 0.0
}

/**
 * The size of a compressed body can leak a secret that shares it with text an attacker chose
 * (BREACH). Session and CSRF tokens are only ever in the body of these routes, so none of them
 * is compressed, whatever its size.
 */
private fun ApplicationCall.carriesCredentials(): Boolean {
  val path = request.path()
  return path.startsWith("/v1/auth/") || path.startsWith("/v1/fixture/")
}
