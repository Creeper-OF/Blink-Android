package com.creeperof.blink.protocol

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory

/**
 * Zero-DOM streaming SAX parser for WebDAV 207 Multi-Status XML (backed by native C Expat on Android
 * and standard SAX on JVM tests). Consumes network `InputStream` directly in O(1) tree memory with
 * zero per-entry `SimpleDateFormat` object allocations.
 */
object WebDavXmlParser {

    private val saxFactory: SAXParserFactory by lazy {
        SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
    }

    private val legacyAsctimeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("EEE MMM d HH:mm:ss yyyy", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
    }

    private val legacyRfcFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
    }

    fun parsePropfindResponse(xml: String, requestedPath: String): List<WebDavEntry> {
        if (xml.isBlank()) return emptyList()
        return parsePropfindStream(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)), requestedPath)
    }

    fun parsePropfindStream(input: InputStream, requestedPath: String): List<WebDavEntry> {
        val normalizedRequested = normalizeDavPath(requestedPath)
        val entries = ArrayList<WebDavEntry>(64)

        val handler = object : DefaultHandler() {
            private var inResponse = false
            private var inPropstat = false
            private var inProp = false
            private var inResourceType = false

            private var responseHref: String = ""
            private var curDisplayName: String = ""
            private var curContentLength: String = ""
            private var curLastModified: String = ""
            private var curStatus: String = ""
            private var curIsCollection: Boolean = false

            // Committed properties from valid (200 OK or implicit) propstat blocks
            private var bestDisplayName: String = ""
            private var bestContentLength: String = ""
            private var bestLastModified: String = ""
            private var bestIsCollection: Boolean = false
            private var has200Propstat: Boolean = false

            private var captureText = false
            private val textBuf = StringBuilder(128)

            private fun localTag(uri: String?, localName: String?, qName: String?): String {
                val candidate = if (!localName.isNullOrEmpty()) localName else qName.orEmpty().substringAfter(':')
                return candidate.lowercase(Locale.ROOT)
            }

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                when (localTag(uri, localName, qName)) {
                    "response" -> {
                        inResponse = true
                        inPropstat = false
                        inProp = false
                        inResourceType = false
                        responseHref = ""
                        bestDisplayName = ""
                        bestContentLength = ""
                        bestLastModified = ""
                        bestIsCollection = false
                        has200Propstat = false
                    }
                    "propstat" -> if (inResponse) {
                        inPropstat = true
                        curDisplayName = ""
                        curContentLength = ""
                        curLastModified = ""
                        curStatus = ""
                        curIsCollection = false
                    }
                    "prop" -> if (inResponse) {
                        inProp = true
                    }
                    "resourcetype" -> if (inProp) {
                        inResourceType = true
                    }
                    "collection" -> if (inResourceType) {
                        if (inPropstat) curIsCollection = true else bestIsCollection = true
                    }
                    "href" -> if (inResponse && !inProp && responseHref.isEmpty()) {
                        captureText = true
                        textBuf.setLength(0)
                    }
                    "displayname", "getcontentlength", "getlastmodified" -> if (inProp) {
                        captureText = true
                        textBuf.setLength(0)
                    }
                    "status" -> if (inPropstat && !inProp) {
                        captureText = true
                        textBuf.setLength(0)
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (captureText && length > 0) {
                    textBuf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = localTag(uri, localName, qName)
                when (tag) {
                    "href" -> if (captureText && inResponse && !inProp) {
                        responseHref = textBuf.toString().trim()
                        captureText = false
                    }
                    "displayname" -> if (captureText && inProp) {
                        val v = textBuf.toString().trim()
                        if (inPropstat) curDisplayName = v else bestDisplayName = v
                        captureText = false
                    }
                    "getcontentlength" -> if (captureText && inProp) {
                        val v = textBuf.toString().trim()
                        if (inPropstat) curContentLength = v else bestContentLength = v
                        captureText = false
                    }
                    "getlastmodified" -> if (captureText && inProp) {
                        val v = textBuf.toString().trim()
                        if (inPropstat) curLastModified = v else bestLastModified = v
                        captureText = false
                    }
                    "status" -> if (captureText && inPropstat && !inProp) {
                        curStatus = textBuf.toString().trim()
                        captureText = false
                    }
                    "resourcetype" -> inResourceType = false
                    "prop" -> inProp = false
                    "propstat" -> if (inPropstat) {
                        // Accept propstat when status is 200 OK or omitted; ignore 404 propstats for missing properties!
                        val isOk = curStatus.isEmpty() || curStatus.contains(" 200 ")
                        if (isOk || !has200Propstat) {
                            if (isOk) has200Propstat = true
                            if (curIsCollection) bestIsCollection = true
                            if (curDisplayName.isNotEmpty()) bestDisplayName = curDisplayName
                            if (curContentLength.isNotEmpty()) bestContentLength = curContentLength
                            if (curLastModified.isNotEmpty()) bestLastModified = curLastModified
                        }
                        inPropstat = false
                    }
                    "response" -> if (inResponse) {
                        commitEntry()
                        inResponse = false
                    }
                }
            }

            private fun commitEntry() {
                if (responseHref.isEmpty()) return
                val decodedPath = extractDecodedDavPath(responseHref)
                val normalizedItemPath = normalizeDavPath(decodedPath)
                if (normalizedItemPath == normalizedRequested) return

                val isDir = bestIsCollection || responseHref.endsWith("/")
                val sizeBytes = if (isDir) {
                    0L
                } else {
                    bestContentLength.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
                val fallbackName = normalizedItemPath.trimEnd('/').substringAfterLast('/')
                val finalName = bestDisplayName.ifEmpty { fallbackName }
                if (finalName.isEmpty()) return

                entries += WebDavEntry(
                    name = finalName,
                    remotePath = normalizedItemPath,
                    isDirectory = isDir,
                    sizeBytes = sizeBytes,
                    lastModified = parseHttpDateMillis(bestLastModified)
                )
            }
        }

        val parser = synchronized(saxFactory) { saxFactory.newSAXParser() }
        parser.parse(InputSource(input), handler)

        entries.sortWith(
            compareByDescending<WebDavEntry> { it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
        return entries
    }

    internal fun extractDecodedDavPath(href: String): String {
        val rawPath = if (href.startsWith("http://", ignoreCase = true) || href.startsWith("https://", ignoreCase = true)) {
            runCatching { URI(href).rawPath }.getOrNull() ?: href
        } else {
            href
        }
        return runCatching {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawPath)
    }

    fun normalizeDavPath(path: String): String {
        val trimmed = path.trim()
        val withoutPrefix = when {
            trimmed == "/dav" || trimmed == "/dav/" -> "/"
            trimmed.startsWith("/dav/") -> trimmed.removePrefix("/dav")
            trimmed.startsWith("/") -> trimmed
            else -> "/$trimmed"
        }
        val collapsed = withoutPrefix.replace(MULTI_SLASH_REGEX, "/")
        return if (collapsed.length > 1 && collapsed.endsWith("/")) {
            collapsed.dropLast(1)
        } else {
            collapsed.ifEmpty { "/" }
        }
    }

    internal fun parseHttpDateMillis(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        // Fast path 1: Thread-safe java.time RFC 1123 (standard WebDAV getlastmodified)
        runCatching {
            return ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }
        // Fast path 2: Thread-safe ISO-8601 (e.g. 2026-12-21T08:00:00Z)
        if (trimmed.length >= 19 && trimmed[4] == '-') {
            runCatching {
                return Instant.parse(trimmed).toEpochMilli()
            }
        }
        // Fallback 3: Cached ThreadLocal SimpleDateFormat for non-standard weekday/timezone strings
        runCatching {
            legacyRfcFmt.get()?.parse(trimmed)?.time?.let { return it }
        }
        runCatching {
            legacyAsctimeFmt.get()?.parse(trimmed)?.time?.let { return it }
        }
        return 0L
    }

    private val MULTI_SLASH_REGEX = Regex("/+")
}
