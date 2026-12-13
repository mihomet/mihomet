package org.mihomet.app.core.root

import org.mihomet.app.core.CoreConstants

/** The same endpoints must be generated, owned by the daemon and targeted by netfilter. */
internal data class TProxyBinding(val port: Int, val ipv6: Boolean) {
    fun validPorts(dns: Int, controller: Int): Boolean =
        setOf(port, dns, controller).let { it.size == 3 && it.all { value -> value in 1..65535 } }

    fun listeners(): List<Map<String, Any>> = buildList {
        add(listener("v4", CoreConstants.LOOPBACK_IPV4))
        if (ipv6) add(listener("v6", CoreConstants.LOOPBACK_IPV6))
    }

    private fun listener(family: String, address: String) = mapOf(
        "name" to "mihomet-tproxy-$family", "type" to "tproxy", "listen" to address,
        "port" to port.toString(), "udp" to true
    )

    /**
     * /proc/PID/net describes the entire network namespace. Match the local endpoint and
     * state, then require its socket inode (field ten) in this daemon's fd table. Read only
     * the ASCII success marker back into the app. Android ABIs store each address word LE.
     */
    fun socketCheck(pid: Int): String {
        require(pid > 0 && port in 1..65535)
        val hex = port.toString(16).uppercase().padStart(4, '0')
        val checks = buildList {
            add("bound tcp 0100007F:$hex 0A")
            add("bound udp 0100007F:$hex 07")
            if (ipv6) {
                add("bound tcp6 00000000000000000000000001000000:$hex 0A")
                add("bound udp6 00000000000000000000000001000000:$hex 07")
            }
        }
        return $$"""
            (
              sockets=$(ls -ln /proc/$$pid/fd 2>/dev/null | grep -F ' -> socket:[') || exit 1
              bound() {
                grep -E "^[[:space:]]*[0-9]+: $2 [^ ]+ $3 " /proc/$$pid/net/"$1" 2>/dev/null | {
                  read -r slot addr peer state queue timer retries uid timeout inode rest || exit 1
                  case "$inode" in ''|0|*[!0-9]*) exit 1;; esac
                  case "$sockets" in *" -> socket:[$inode]"*) true;; *) false;; esac
                }
              }
              $${checks.joinToString(" && ")} && echo READY
            )
        """.trimIndent()
    }

    companion object {
        /** Re-adopt the saved session, never ports from preferences edited after its start. */
        fun fromRuntime(root: Map<*, *>): TProxyBinding? {
            if (root["allow-lan"] != false || root["bind-address"] != CoreConstants.LOOPBACK_IPV4) return null
            val ipv6 = root["ipv6"] as? Boolean ?: return null
            val dns = (root["dns"] as? Map<*, *>)?.get("listen") as? String ?: return null
            val controller = root["external-controller"] as? String ?: return null
            val binding = if ("tproxy-port" in root) {
                // The old implicit listener with allow-lan=false binds only IPv4.
                val legacy = root["tproxy-port"] as? Int ?: return null
                if (ipv6 || "listeners" in root) return null
                TProxyBinding(legacy, false)
            } else {
                val listeners = root["listeners"] as? List<*> ?: return null
                val first = listeners.firstOrNull() as? Map<*, *> ?: return null
                val port = (first["port"] as? String)?.toIntOrNull() ?: return null
                TProxyBinding(port, ipv6).takeIf { listeners == it.listeners() } ?: return null
            }
            val local = "${CoreConstants.LOOPBACK_IPV4}:"
            if (!dns.startsWith(local) || !controller.startsWith(local)) return null
            val dnsPort = dns.removePrefix(local).toIntOrNull() ?: return null
            val controllerPort = controller.removePrefix(local).toIntOrNull() ?: return null
            if (!binding.validPorts(dnsPort, controllerPort)) return null
            if (listOf("port", "mixed-port", "socks-port", "redir-port").any {
                    root[it]?.toString()?.toIntOrNull() == binding.port
                }) return null
            return binding
        }
    }
}
