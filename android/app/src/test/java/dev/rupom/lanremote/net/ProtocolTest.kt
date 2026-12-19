package dev.rupom.lanremote.net

import dev.rupom.lanremote.data.Computer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private val lan = Endpoint("192.168.0.2", 7575)
    private val mesh = Endpoint("100.96.0.2", 7575)
    private val pc = Computer("pc", "PC", false, lan.host, lan.port, true, null, 0, emptyList(), mesh)
    private val info = HelloInfo("PC", null, null, null, true, true, false, emptyList())

    @Test fun upgradesOnlyVerifiedRoute() = runBlocking {
        for (ep in listOf(lan, mesh)) {
            val calls = mutableListOf<Endpoint>()
            val result = HostApi.probeAddress(ep) {
                calls.add(it)
                if (it.https) HelloResult.Ok(info, true) else HelloResult.Unreachable
            }
            assertEquals(listOf(ep, ep.copy(https = true)), calls)
            assertEquals(HelloResult.Ok(info, true), result)
            val updated = pc.withHttpsFor(ep)
            assertEquals(ep == lan, updated.https)
            assertEquals(ep == mesh, updated.mesh!!.https)
            assertEquals(pc.id, updated.id)
        }
    }

    @Test fun meshOnlyKeepsBothAddressesInSync() {
        val saved = pc.copy(host = mesh.host).withHttpsFor(mesh)
        assertEquals(saved.endpoint, saved.mesh)
        assertEquals("100.96.0.2", saved.endpoint.display)
        assertEquals("https://100.96.0.2:7575", saved.endpoint.baseUrl)
    }

    @Test fun noDowngradeOrCertificateBypass() = runBlocking {
        val calls = mutableListOf<Endpoint>()
        val result = HostApi.probeAddress(lan.copy(https = true)) {
            calls.add(it)
            HelloResult.CertificateError
        }
        assertEquals(HelloResult.CertificateError, result)
        assertEquals(listOf(lan.copy(https = true)), calls)
    }

    @Test fun detectsHttpAutomaticallyPerRoute() = runBlocking {
        for (ep in listOf(lan, mesh)) {
            val secure = ep.copy(https = true)
            val both = pc.withHttpsFor(lan).withHttpsFor(mesh)
            for (failure in listOf(HelloResult.TlsError, HelloResult.Unreachable)) {
                val result = HostApi.probeAddress(secure) {
                    if (it.https) failure else HelloResult.Ok(info)
                }
                assertEquals(HelloResult.Ok(info, false), result)
                val accepted = both.withHttpsFor(secure, false)
                assertEquals(ep != lan, accepted.https)
                assertEquals(ep != mesh, accepted.mesh!!.https)
            }
        }
    }

    @Test fun unreachableOrUnrelatedServerDoesNotOfferHttp() = runBlocking {
        for (failure in listOf(HelloResult.Unreachable, HelloResult.Denied, HelloResult.NotLanRemote)) {
            assertEquals(HelloResult.TlsError, HostApi.probeAddress(mesh.copy(https = true)) {
                if (it.https) HelloResult.TlsError else failure
            })
        }
    }

    @Test fun repeatedProtocolChangesKeepTheSameIpAndPort() = runBlocking {
        var current = pc
        for (secure in listOf(true, false, true, false)) {
            val address = current.mesh!!
            val reply = HostApi.probeAddress(address) {
                if (it.https == secure) HelloResult.Ok(info, secure) else HelloResult.TlsError
            } as HelloResult.Ok
            current = current.withHttpsFor(address, reply.secure)
            assertEquals(mesh.host, current.mesh!!.display)
            assertEquals(mesh.port, current.mesh!!.port)
            assertEquals(secure, current.mesh!!.https)
            assertEquals(lan, current.endpoint)
        }
    }

    @Test fun workingHttpNeedsNoRetry() = runBlocking {
        val result = HostApi.probeAddress(lan) {
            assertEquals(lan, it)
            HelloResult.Ok(info)
        }
        assertEquals(HelloResult.Ok(info), result)
    }
}
