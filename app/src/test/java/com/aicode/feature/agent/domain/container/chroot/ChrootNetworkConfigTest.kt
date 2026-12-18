package com.aicode.feature.agent.domain.container.chroot

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import io.mockk.every
import io.mockk.mockk
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootNetworkConfigTest {
    @Test
    fun resolverUsesDistinctUsableIpv4AndIpv6ServersWithinBound() {
        val configured = ChrootNetworkConfig.resolvConf(listOf(
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("192.0.2.53"),
            InetAddress.getByName("2001:db8::53"),
            InetAddress.getByName("192.0.2.53"),
            InetAddress.getByName("198.51.100.53"),
            InetAddress.getByName("203.0.113.53")
        ))

        val expectedIpv6 = requireNotNull(InetAddress.getByName("2001:db8::53").hostAddress).substringBefore('%')
        assertEquals("nameserver 192.0.2.53\nnameserver $expectedIpv6\nnameserver 198.51.100.53\n", configured)
    }

    @Test
    fun resolverDoesNotPublishLoopbackOrLinkLocalOnlyLists() {
        assertNull(ChrootNetworkConfig.resolvConf(listOf(
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("169.254.1.1"),
            InetAddress.getByName("fe80::1")
        )))
    }

    @Test
    fun resolverTracksCurrentDefaultNetworkAndReturnsNoOverrideWhenUnavailable() {
        val connectivity = mockk<ConnectivityManager>()
        val wifi = mockk<Network>()
        val mobile = mockk<Network>()
        val wifiProperties = mockk<LinkProperties>()
        val mobileProperties = mockk<LinkProperties>()
        every { connectivity.activeNetwork } returnsMany listOf(wifi, wifi, mobile, mobile, mobile, null)
        every { connectivity.getLinkProperties(wifi) } returns wifiProperties
        every { connectivity.getLinkProperties(mobile) } returnsMany listOf(mobileProperties, null)
        every { wifiProperties.dnsServers } returns listOf(InetAddress.getByName("192.0.2.53"))
        every { mobileProperties.dnsServers } returns listOf(InetAddress.getByName("198.51.100.53"))
        assertEquals("nameserver 192.0.2.53\n", ChrootNetworkConfig.currentResolvConf(connectivity))
        assertEquals("nameserver 198.51.100.53\n", ChrootNetworkConfig.currentResolvConf(connectivity))
        assertNull(ChrootNetworkConfig.currentResolvConf(connectivity))
        assertNull(ChrootNetworkConfig.currentResolvConf(connectivity))
        assertNull(ChrootNetworkConfig.resolvConf(emptyList()))
    }

    @Test
    fun networkChangedWhileReadingPropertiesDiscardsOldDnsThenRecovers() {
        val connectivity = mockk<ConnectivityManager>()
        val old = mockk<Network>()
        val next = mockk<Network>()
        val props = mockk<LinkProperties>()
        every { connectivity.activeNetwork } returnsMany listOf(old, next, null, next, next)
        every { connectivity.getLinkProperties(any()) } returns props
        every { props.dnsServers } returns listOf(InetAddress.getByName("192.0.2.53"))
        assertNull(ChrootNetworkConfig.currentResolvConf(connectivity))
        assertNull(ChrootNetworkConfig.currentResolvConf(connectivity))
        assertEquals("nameserver 192.0.2.53\n", ChrootNetworkConfig.currentResolvConf(connectivity))
    }

    @Test
    fun aptKeepsIndependentHttpAndHttpsProxiesAndRejectsControlCharacters() {
        val proxy = mapOf("HTTP_PROXY" to "http://first.example:3128", "HTTPS_PROXY" to "http://second.example:8080")
        val config = ChrootNetworkConfig.aptRuntimeConfig(proxy)
        val unicode = ChrootNetworkConfig.aptRuntimeConfig(mapOf("HTTP_PROXY" to "http://测试:密钥@proxy.example:3128"))
        assertTrue(unicode.contains("http://%E6%B5%8B%E8%AF%95:%E5%AF%86%E9%92%A5@proxy.example:3128"))
        assertTrue(unicode.all { it.code < 128 })
        assertTrue(config.contains("Acquire::http::Proxy \"http://first.example:3128\";"))
        assertTrue(config.contains("Acquire::https::Proxy \"http://second.example:8080\";"))
        for (invalid in listOf("http://proxy.example:3128\n", "http://proxy.example:3128\r", "http://proxy.example:\u0000")) {
            assertThrows(IllegalArgumentException::class.java) {
                ChrootNetworkConfig.aptRuntimeConfig(mapOf("HTTP_PROXY" to invalid))
            }
        }
    }

    @Test
    fun environmentSelectsTheChrootToolAheadOfTheSharedBinUnlessExplicitlyOverridden() {
        val defaults = chrootEnvironment(emptyMap(), emptyMap(), emptyMap())
        assertTrue(defaults.single { it.startsWith("PATH=") }.startsWith("PATH=/root/.aicode/bin/chroot:/root/.aicode/bin:"))
        assertTrue("PATH=/custom" in chrootEnvironment(mapOf("PATH" to "/custom"), emptyMap(), emptyMap()))
        assertTrue("PATH=/task" in chrootEnvironment(mapOf("PATH" to "/custom"), mapOf("PATH" to "/task"), emptyMap()))
    }

    @Test
    fun gitTrustDefaultsToTheGuestWorkspaceWithoutChangingUserConfiguration() {
        val defaults = chrootEnvironment(emptyMap(), emptyMap(), emptyMap()).associate {
            it.substringBefore('=') to it.substringAfter('=')
        }
        assertEquals("2", defaults["GIT_CONFIG_COUNT"])
        assertEquals("safe.directory", defaults["GIT_CONFIG_KEY_0"])
        assertEquals("/root/workspace", defaults["GIT_CONFIG_VALUE_0"])
        assertTrue(defaults.values.none { it == "*" })
        assertTrue("GIT_CONFIG_GLOBAL" !in defaults)
        val custom = chrootEnvironment(
            mapOf("GIT_CONFIG_COUNT" to "0"),
            mapOf("GIT_CONFIG_GLOBAL" to "/root/user.gitconfig"), emptyMap()
        ).associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("2", custom["GIT_CONFIG_COUNT"])
        assertEquals("/root/user.gitconfig", custom["GIT_CONFIG_GLOBAL"])
        assertEquals("includeIf.gitdir:/root/workspace/.path", defaults["GIT_CONFIG_KEY_1"])
        assertEquals("/root/.aicode/git-auth/gitconfig.credential", defaults["GIT_CONFIG_VALUE_1"])
        assertEquals("0", defaults["GIT_TERMINAL_PROMPT"])
        assertEquals("/bin/false", defaults["GIT_ASKPASS"])
        assertEquals("/bin/false", defaults["SSH_ASKPASS"])
        assertEquals("1", defaults["AICODE_CRED_NO_PROMPT"])
    }

    @Test
    fun storedCredentialsAppendToExistingGitConfigurationAndCannotEnableInteractiveFallback() {
        val result = chrootEnvironment(mapOf(
            "GIT_CONFIG_COUNT" to "1", "GIT_CONFIG_KEY_0" to "user.name", "GIT_CONFIG_VALUE_0" to "Synthetic User",
            "GIT_TERMINAL_PROMPT" to "1", "GIT_ASKPASS" to "/tmp/unsafe", "AICODE_CRED_NO_PROMPT" to ""
        ), emptyMap(), emptyMap()).associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("3", result["GIT_CONFIG_COUNT"])
        assertEquals("user.name", result["GIT_CONFIG_KEY_0"])
        assertEquals("Synthetic User", result["GIT_CONFIG_VALUE_0"])
        assertEquals("safe.directory", result["GIT_CONFIG_KEY_1"])
        assertEquals("includeIf.gitdir:/root/workspace/.path", result["GIT_CONFIG_KEY_2"])
        assertEquals("0", result["GIT_TERMINAL_PROMPT"])
        assertEquals("/bin/false", result["GIT_ASKPASS"])
        assertEquals("1", result["AICODE_CRED_NO_PROMPT"])
        for (invalid in listOf("-1", "33", "01", "1\n", "no")) {
            assertThrows(IllegalArgumentException::class.java) {
                chrootEnvironment(mapOf("GIT_CONFIG_COUNT" to invalid), emptyMap(), emptyMap())
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            chrootEnvironment(mapOf("GIT_CONFIG_COUNT" to "1"), emptyMap(), emptyMap())
        }
    }

    @Test
    fun gitUsesSocksForHttpsWithoutChangingTheTerminalOrAptEnvironment() {
        val proxy = LoopbackProxy.allocate().environment("localhost,127.0.0.1")
        val git = chrootEnvironment(emptyMap(), emptyMap(), AppProxy.forLocalGit(proxy))
        val terminal = chrootEnvironment(emptyMap(), emptyMap(), proxy)
        for (key in listOf("HTTPS_PROXY", "https_proxy")) {
            assertTrue("$key=${proxy.getValue("ALL_PROXY")}" in git)
            assertTrue("$key=${proxy.getValue("HTTP_PROXY")}" in terminal)
        }
        assertTrue(ChrootNetworkConfig.aptRuntimeConfig(proxy).contains("Acquire::https::Proxy \"${proxy.getValue("HTTP_PROXY")}\";"))
        assertTrue("GIT_TERMINAL_PROMPT=0" in git)
        assertTrue("no_proxy=localhost,127.0.0.1" in git)
    }

    @Test
    fun httpProxyIsAvailableToCommonClientsAndApt() {
        val raw = mapOf(
            "HTTP_PROXY" to "http://user:secret@proxy.example:3128",
            "HTTPS_PROXY" to "http://user:secret@proxy.example:3128",
            "ALL_PROXY" to "http://user:secret@proxy.example:3128",
            "NO_PROXY" to "localhost,127.0.0.1"
        )

        val env = chrootEnvironment(mapOf("APT_CONFIG" to "/etc/apt/apt.conf"),
            mapOf("APT_CONFIG" to "/tmp/user-apt.conf"), raw).toSet()
        assertTrue("http_proxy=http://user:secret@proxy.example:3128" in env)
        assertTrue("https_proxy=http://user:secret@proxy.example:3128" in env)
        assertTrue("no_proxy=localhost,127.0.0.1" in env)
        assertTrue("APT_CONFIG=/root/.aicode/apt-runtime.conf" in env)
        assertEquals(
            "APT::Sandbox::User \"root\";\n" +
                "Acquire::http::Proxy \"http://user:secret@proxy.example:3128\";\n" +
                "Acquire::https::Proxy \"http://user:secret@proxy.example:3128\";\n",
            ChrootNetworkConfig.aptRuntimeConfig(raw)
        )
    }

    @Test
    fun socks5ProxyUsesRemoteDnsAndAptKeepsRootDownloadIdentity() {
        val socks = mapOf("ALL_PROXY" to "socks5h://proxy.example:1080", "NO_PROXY" to "localhost")
        val env = chrootEnvironment(emptyMap(), emptyMap(), socks).toSet()
        assertTrue("all_proxy=socks5h://proxy.example:1080" in env)
        assertTrue(env.none { it.startsWith("http_proxy=") || it.startsWith("https_proxy=") })
        assertEquals(
            "APT::Sandbox::User \"root\";\n" +
                "Acquire::http::Proxy \"socks5h://proxy.example:1080\";\n" +
                "Acquire::https::Proxy \"socks5h://proxy.example:1080\";\n",
            ChrootNetworkConfig.aptRuntimeConfig(socks)
        )

        val noProxy = chrootEnvironment(emptyMap(), emptyMap(), emptyMap()).toSet()
        assertTrue("APT_CONFIG=/root/.aicode/apt-runtime.conf" in noProxy)
        assertTrue(noProxy.none { it.endsWith("_proxy=") })
        assertEquals("APT::Sandbox::User \"root\";\n", ChrootNetworkConfig.aptRuntimeConfig(emptyMap()))
    }
}
