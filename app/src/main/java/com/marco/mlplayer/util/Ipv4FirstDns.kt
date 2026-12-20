package com.marco.mlplayer.util

import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Prova prima gli indirizzi IPv4: su alcune reti mobili e router l'IPv6 si blocca o va in timeout e le
 * richieste a YouTube restano appese. L'ordine è l'unica cosa che cambia: gli IPv6 restano come ripiego.
 */
object Ipv4FirstDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
}
