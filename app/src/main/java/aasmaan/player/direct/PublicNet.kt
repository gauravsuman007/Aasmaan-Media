package aasmaan.player.direct

import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The only network a scraper gets: PUBLIC addresses, no cookies, none of the
 * app's headers or the server's password. The scrapers parse (and one site
 * ships code that drives) what strangers' websites say, so nothing they ask
 * for may reach the home network.
 */
object PublicNet {
    fun isPublic(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address
        val first = b[0].toInt() and 0xff
        if (a is Inet4Address) return !(first == 0 || (first == 100 && (b[1].toInt() and 0xc0) == 64))
        return (first and 0xfe) != 0xfc
    }

    private val literal = Regex("^[0-9.]+$|:")

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(10, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    Dns.SYSTEM.lookup(hostname).filter(::isPublic).ifEmpty { throw UnknownHostException("$hostname is not a public host") }
            })
            // An address written as a number never reaches the DNS check above.
            .addNetworkInterceptor { chain ->
                val host = chain.request().url.host
                if (literal.containsMatchIn(host) && !isPublic(InetAddress.getByName(host))) throw IOException("not a public host")
                chain.proceed(chain.request())
            }
            .build()
    }
}
