package dev.remotegpt.app.ui

import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import org.junit.Assert.*
import org.junit.Test

class HostRouteDetailsTest {
    @Test fun routePreviewUsesTheEditedUsernameOnlyOnEndpointsThatNeedIt() {
        val endpoint = SshEndpoint("host.example")
        assertEquals("host.example:22", endpoint.addressLabel())
        assertEquals("dev@host.example:22", endpoint.addressLabel(" dev "))
        assertEquals("fixed@host.example:22", endpoint.copy(username = "fixed").addressLabel("dev"))
    }

    @Test fun duplicateNamesShowOnlyTheRouteInformationNeededToTellThemApart() {
        val target = SshEndpoint("2001:db8::1", 2222, "dev")
        val direct = HostProfile(name = "demo", endpoint = target)
        val viaA = HostProfile(name = "demo", endpoint = target.copy(),
            jumps = listOf(SshEndpoint("jump.example", 22, "a")))
        val viaB = HostProfile(name = "demo", endpoint = target.copy(),
            jumps = listOf(SshEndpoint("jump.example", 22, "b")))
        val other = HostProfile(name = "demo", endpoint = SshEndpoint("other.example", 22, "dev"),
            jumps = viaA.jumps)
        val unique = HostProfile(name = "unique", endpoint = target)
        val details = duplicateHostDetails(listOf(direct, viaA, viaB, other, unique))
        assertNull(details[unique.id])
        assertEquals("dev@[2001:db8::1]:2222", details[direct.id])
        assertEquals("a@jump.example:22 → dev@[2001:db8::1]:2222", details[viaA.id])
        assertEquals("b@jump.example:22 → dev@[2001:db8::1]:2222", details[viaB.id])
        assertEquals("dev@other.example:22", details[other.id])
    }
}
