package io.github.gcbond.openhc.core.auth

import io.github.gcbond.openhc.core.common.identity.AuthServiceIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 按服务找最近一次配对用的本机身份：蓝牙地址来源变了、算出的 deviceId 跟着变时，配对记录里的身份不能丢。 */
class InMemoryTrustStoreTest {

    private val service = ServiceId.of(AuthServiceIdentity("org.example.auth", "EXAMPLE"))
    private val other = ServiceId.of(AuthServiceIdentity("org.example.other", "EXAMPLE"))

    private fun identity(id: String, seed: Int = 1) =
        LocalIdentity(service, id.toByteArray(Charsets.US_ASCII), ByteArray(32) { (seed + it).toByte() })

    private fun peer(id: String) = TrustedPeer(service, id.toByteArray(Charsets.US_ASCII), ByteArray(32) { 7 })

    @Test
    fun findsTheMostRecentlyCommittedIdentityForTheService() {
        val store = InMemoryTrustStore()
        assertNull(store.findAnyLocalIdentity(service))

        val first = identity("AAA", seed = 1)
        store.commitPairing(first, peer("PHONE1"))
        assertEquals(first.privateKey.toList(), store.findAnyLocalIdentity(service)!!.privateKey.toList())

        val second = identity("BBB", seed = 2)
        store.commitPairing(second, peer("PHONE2"))
        assertEquals(second.privateKey.toList(), store.findAnyLocalIdentity(service)!!.privateKey.toList(), "最近一次配对的")
    }

    @Test
    fun otherServicesAreNotMixed() {
        val store = InMemoryTrustStore()
        store.commitPairing(identity("AAA"), peer("PHONE1"))
        assertNull(store.findAnyLocalIdentity(other))
    }
}
