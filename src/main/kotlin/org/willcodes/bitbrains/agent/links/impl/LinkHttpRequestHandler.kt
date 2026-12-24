package org.willcodes.bitbrains.agent.links.impl

import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpHeaderValues
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.QueryStringDecoder
import org.jetbrains.ide.HttpRequestHandler
import org.willcodes.bitbrains.agent.links.LinkOpener
import org.willcodes.bitbrains.core.links.LinkParser
import org.willcodes.bitbrains.core.links.LinkText

/**
 * Serves `http://localhost:<port>/api/bitbrains/open?...` on the IDE's built-in web server.
 *
 * Every method on the path is claimed so that anything but `GET` gets 405 rather than falling through. The
 * platform's own checks stay in force: the `Host` must be this machine, and an `Origin` or `Referer`, when sent, must be
 * local, otherwise the request never reaches this handler. A page can load an address without either, so a request the
 * browser says is not a page being opened is refused here. No cross-origin header is ever sent. The link is followed
 * after the answer is written, on another thread. Nothing in a request is logged.
 */
public class LinkHttpRequestHandler : HttpRequestHandler() {
    override fun isSupported(request: FullHttpRequest): Boolean = checkPrefix(request.uri(), LinkText.HTTP_PREFIX)

    override fun process(urlDecoder: QueryStringDecoder, request: FullHttpRequest, context: ChannelHandlerContext): Boolean {
        val headers = request.headers()
        val opened = LinkRequests.isOpened(headers.getAll(FETCH_DESTINATION), headers.getAll(FETCH_MODE), headers.getAll(PURPOSE))
        // The platform's decoder is not used: it throws on a malformed escape. The request is read from its raw text.
        val response = LinkRequests.respond(LinkParser.getInstance(), request.method().name(), request.uri(), opened)
        val httpResponse = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, response.status, Unpooled.wrappedBuffer(response.body.toByteArray(Charsets.UTF_8)))
        httpResponse.headers().apply {
            set(HttpHeaderNames.CONTENT_TYPE, response.contentType)
            set(HttpHeaderNames.CONTENT_LENGTH, httpResponse.content().readableBytes())
            set(HttpHeaderNames.CACHE_CONTROL, "no-store")
            set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
            set("X-Content-Type-Options", "nosniff")
            set("Referrer-Policy", "no-referrer")
            set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
            if (response.status == HttpResponseStatus.METHOD_NOT_ALLOWED) set(HttpHeaderNames.ALLOW, "GET")
        }
        context.channel().writeAndFlush(httpResponse).addListener(ChannelFutureListener.CLOSE)
        response.link?.let { LinkOpener.getInstance().open(it, response.server) }
        return true
    }

    private companion object {
        const val FETCH_DESTINATION = "Sec-Fetch-Dest"
        const val FETCH_MODE = "Sec-Fetch-Mode"
        const val PURPOSE = "Sec-Purpose"
    }
}
