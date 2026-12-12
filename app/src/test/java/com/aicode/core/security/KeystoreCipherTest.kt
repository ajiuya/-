package com.aicode.core.security

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.local.dao.AIProviderDao
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import com.aicode.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aicode.feature.workspace.domain.AgentConfigKind
import com.aicode.feature.workspace.domain.RemoteAgentConfigDiskStore
import com.aicode.feature.workspace.domain.RemoteAgentConfigFingerprint
import com.aicode.feature.workspace.domain.RemoteAgentConfigKey
import com.aicode.feature.workspace.domain.RemoteAgentConfigProfile
import com.aicode.feature.workspace.domain.RemoteAgentConfigProtocol
import com.aicode.feature.workspace.domain.RemoteAgentConfigServer
import io.mockk.Called
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.InputStream
import java.io.OutputStream
import java.security.InvalidAlgorithmParameterException
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class KeystoreCipherTest {
    private lateinit var state: StoreState
    private lateinit var fakeProvider: Provider
    private lateinit var cipherProvider: Provider
    private var previousProvider: Provider? = null
    private var previousProviderPosition = -1
    private var providerInstalled = false

    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
        cipherProvider = Cipher.getInstance(TRANSFORMATION).provider
        val generatorProvider = KeyGenerator.getInstance("AES").provider
        state = StoreState()
        fakeProvider = FakeAndroidKeyStoreProvider(state, generatorProvider)
        previousProvider = Security.getProvider(PROVIDER)
        previousProviderPosition = Security.getProviders().indexOfFirst { it === previousProvider } + 1
        if (previousProvider != null) Security.removeProvider(PROVIDER)
        val position = if (previousProviderPosition > 0) previousProviderPosition else Security.getProviders().size + 1
        assertEquals(position, Security.insertProviderAt(fakeProvider, position))
        providerInstalled = true
        assertSame(fakeProvider, Security.getProvider(PROVIDER))
    }

    @After
    fun tearDown() {
        try {
            if (providerInstalled) {
                assertSame(fakeProvider, Security.getProvider(PROVIDER))
                assertEquals(0, state.deleteCalls)
                assertEquals(0, state.setEntryCalls)
            }
        } finally {
            try {
                if (providerInstalled && Security.getProvider(PROVIDER) === fakeProvider) {
                    Security.removeProvider(PROVIDER)
                }
                previousProvider?.let {
                    assertEquals(previousProviderPosition, Security.insertProviderAt(it, previousProviderPosition))
                    assertSame(it, Security.getProviders()[previousProviderPosition - 1])
                }
            } finally {
                unmockkObject(FileLogger)
            }
        }
    }

    @Test
    fun nullCertificateMetadataReproducesOldGetEntryCrashButExistingEnvelopeStillDecrypts() {
        state.certificateMetadataFault = true
        val envelope = existingEnvelope()
        val unchanged = envelope.copyOf()
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        assertSame(TEST_KEY, store.getKey(ALIAS, null))
        assertTrue(store.containsAlias(ALIAS))
        assertTrue(store.isCertificateEntry(ALIAS))
        assertNull(store.getCertificate(ALIAS))
        val error = assertThrows(NullPointerException::class.java) { store.getEntry(ALIAS, null) }
        assertTrue(error.stackTrace.any { it.className == "java.security.KeyStore\$TrustedCertificateEntry" })
        assertTrue(error.stackTrace.any { it.className == "java.security.KeyStoreSpi" && it.methodName == "engineGetEntry" })
        val entryCalls = state.getEntryCalls
        val certificateCalls = state.certificateCalls

        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(envelope))
        assertEquals(PLAIN_TEXT, KeystoreCipher.decryptString(asString(envelope)))
        assertArrayEquals(PLAIN, decryptWithJvm(KeystoreCipher.encryptBytes(PLAIN), TEST_KEY))
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(envelope))
        assertArrayEquals(unchanged, envelope)
        assertSame(TEST_KEY, state.key)
        assertEquals(entryCalls, state.getEntryCalls)
        assertEquals(certificateCalls, state.certificateCalls)
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun getKeyRuntimeFailuresDoNotInterruptFlowAndEncryptionFailsClosed() = runBlocking {
        val envelope = existingEnvelope()
        for (failure in runtimeFailures()) {
            state.failureStage = FailureStage.GET_KEY
            state.failure = failure
            val values = flowOf(asString(envelope), "legacy-after-failure")
                .map { KeystoreCipher.decryptString(it) }.toList()
            assertEquals(listOf("", "legacy-after-failure"), values)
            assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(envelope))
            assertEncryptionFailure(failure)
            assertSame(TEST_KEY, state.key)
            assertTrue(state.aliasPresent)
        }
        state.failureStage = null
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(envelope))
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun providerInitializationAndLoadRuntimeFailuresAreSafeForReadsAndPreserveTheirCauseForWrites() {
        val envelope = existingEnvelope()
        for (stage in listOf(FailureStage.OPEN, FailureStage.LOAD)) {
            for (failure in runtimeFailures()) {
                state.failureStage = stage
                state.failure = failure
                assertEquals("", KeystoreCipher.decryptString(asString(envelope)))
                assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(envelope))
                val error = assertThrows(KeyStoreException::class.java) { KeystoreCipher.encryptString(PLAIN_TEXT) }
                assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
                assertSame(TEST_KEY, state.key)
                assertTrue(state.aliasPresent)
            }
        }
        state.failureStage = null
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(envelope))
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun aliasLookupRuntimeFailureNeverCreatesOrReplacesAKey() {
        state.key = null
        for (failure in runtimeFailures()) {
            state.failureStage = FailureStage.CONTAINS_ALIAS
            state.failure = failure
            assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(existingEnvelope()))
            assertEncryptionFailure(failure)
            assertTrue(state.aliasPresent)
            assertNull(state.key)
        }
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun occupiedAliasesWithMissingOrNonSecretKeysAreNeverRegenerated() {
        val otherKey = object : Key {
            override fun getAlgorithm() = "RSA"
            override fun getFormat() = "RAW"
            override fun getEncoded() = byteArrayOf(1, 2, 3)
        }
        for (key in listOf(null, otherKey)) {
            state.key = key
            assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(existingEnvelope()))
            assertEquals("", KeystoreCipher.decryptString(asString(existingEnvelope())))
            assertThrows(KeyStoreException::class.java) { KeystoreCipher.encryptBytes(PLAIN) }
            assertThrows(KeyStoreException::class.java) { KeystoreCipher.encryptString(PLAIN_TEXT) }
            assertSame(key, state.key)
            assertTrue(state.aliasPresent)
            assertEquals(0, state.generateCalls)
            assertEquals(0, state.generatorInitCalls)
        }
    }

    @Test
    fun missingKeyDuringDecryptDoesNotInitializeOrGenerateAReplacement() {
        state.aliasPresent = false
        state.key = null
        val envelope = existingEnvelope()
        assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(envelope))
        assertEquals("", KeystoreCipher.decryptString(asString(envelope)))
        assertFalse(state.aliasPresent)
        assertNull(state.key)
        assertEquals(0, state.generatorInitCalls)
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun freshEncryptionGeneratesOnceWithTheOriginalAliasAndAesGcmParametersThenReusesThatKey() {
        state.aliasPresent = false
        state.key = null
        val first = KeystoreCipher.encryptBytes(PLAIN)
        val generatedKey = state.key as SecretKey
        val second = KeystoreCipher.encryptString(PLAIN_TEXT)
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(first))
        assertEquals(PLAIN_TEXT, KeystoreCipher.decryptString(second))
        assertArrayEquals(PLAIN, decryptWithJvm(first, generatedKey))
        assertSame(generatedKey, state.key)
        assertTrue(state.aliasPresent)
        assertEquals(1, state.generatorInitCalls)
        assertEquals(1, state.generateCalls)
        val spec = requireNotNull(state.generationSpec)
        assertEquals(ALIAS, spec.keystoreAlias)
        assertEquals(256, spec.keySize)
        assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
        assertArrayEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes)
        assertArrayEquals(arrayOf(KeyProperties.ENCRYPTION_PADDING_NONE), spec.encryptionPaddings)
    }

    @Test
    fun keyGenerationRuntimeFailuresPropagateAsSecurityFailuresWithoutProducingPlaintext() {
        state.aliasPresent = false
        state.key = null
        for (stage in listOf(FailureStage.GENERATOR_INIT, FailureStage.GENERATE)) {
            for (failure in runtimeFailures()) {
                state.failureStage = stage
                state.failure = failure
                assertEncryptionFailure(failure)
                assertFalse(state.aliasPresent)
                assertNull(state.key)
            }
        }
        state.failureStage = null
        val encrypted = KeystoreCipher.encryptBytes(PLAIN)
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(encrypted))
    }

    @Test
    fun repeatedEncryptionUsesDifferentIvsAndKeepsTheExistingByteEnvelopeFormat() {
        val first = KeystoreCipher.encryptBytes(PLAIN)
        val second = KeystoreCipher.encryptBytes(PLAIN)
        assertTrue(KeystoreCipher.isEncryptedBytes(first))
        assertArrayEquals(MAGIC, first.copyOfRange(0, MAGIC.size))
        assertEquals(MAGIC.size + IV_LEN + PLAIN.size + TAG_BYTES, first.size)
        assertFalse(first.copyOfRange(MAGIC.size, MAGIC.size + IV_LEN)
            .contentEquals(second.copyOfRange(MAGIC.size, MAGIC.size + IV_LEN)))
        assertFalse(first.contentEquals(second))
        assertArrayEquals(PLAIN, decryptWithJvm(first, TEST_KEY))
        assertArrayEquals(PLAIN, decryptWithJvm(second, TEST_KEY))
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun stringEncryptionPreservesPrefixBase64Utf8AndCompatibilityWithIndependentEnvelopes() {
        val text = "synthetic-密钥-🔑\u0000-line\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val encrypted = KeystoreCipher.encryptString(text)
        assertTrue(KeystoreCipher.isEncryptedString(encrypted))
        assertTrue(encrypted.startsWith(STRING_PREFIX))
        assertFalse(encrypted.contains(text))
        val body = Base64.getDecoder().decode(encrypted.removePrefix(STRING_PREFIX))
        assertArrayEquals(bytes, decryptWithJvm(body, TEST_KEY))
        assertEquals(text, KeystoreCipher.decryptString(encrypted))
        assertEquals(text, KeystoreCipher.decryptString(asString(existingEnvelope(bytes))))
    }

    @Test
    fun tamperedTruncatedOrWrongKeyCiphertextReturnsEmptyWithoutReplacingTheKey() {
        val envelope = existingEnvelope()
        val tampered = envelope.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val truncated = (0 until TAG_BYTES).map { envelope.copyOf(MAGIC.size + IV_LEN + it) }
        for (invalid in listOf(tampered) + truncated) {
            assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(invalid))
            assertEquals("", KeystoreCipher.decryptString(asString(invalid)))
        }
        val wrongKey = SecretKeySpec(ByteArray(32) { 0x7f.toByte() }, "AES")
        state.key = wrongKey
        assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(envelope))
        assertEquals("", KeystoreCipher.decryptString(asString(envelope)))
        assertSame(wrongKey, state.key)
        state.key = TEST_KEY
        assertArrayEquals(PLAIN, KeystoreCipher.decryptBytes(envelope))
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun emptyAndLegacyPlaintextStringsNeverAccessTheKeyStore() {
        state.failureStage = FailureStage.OPEN
        state.failure = ProviderException("Synthetic unavailable provider")
        assertEquals("", KeystoreCipher.encryptString(""))
        for (plain in listOf("", "legacy-api-key", " AICODEENC1:legacy", "AICODEENC0:legacy")) {
            assertEquals(plain, KeystoreCipher.decryptString(plain))
            assertFalse(KeystoreCipher.isEncryptedString(plain))
        }
        assertFalse(KeystoreCipher.isEncryptedString(null))
        assertEquals(0, state.openCalls)
    }

    @Test
    fun emptyBytesStillRoundTripThroughAnAuthenticatedEnvelope() {
        val envelope = KeystoreCipher.encryptBytes(byteArrayOf())
        assertEquals(MAGIC.size + IV_LEN + TAG_BYTES, envelope.size)
        assertTrue(KeystoreCipher.isEncryptedBytes(envelope))
        assertArrayEquals(byteArrayOf(), decryptWithJvm(envelope, TEST_KEY))
        assertArrayEquals(byteArrayOf(), KeystoreCipher.decryptBytes(envelope))
        assertEquals(0, state.generateCalls)
    }

    @Test
    fun malformedStringsAndNonEnvelopeBytesKeepTheirOriginalFailureBehaviorWithoutKeyAccess() {
        for (value in listOf(STRING_PREFIX, STRING_PREFIX + "%%%", asString(byteArrayOf(1, 2, 3)))) {
            assertTrue(KeystoreCipher.isEncryptedString(value))
            assertEquals("", KeystoreCipher.decryptString(value))
        }
        for (bytes in listOf(byteArrayOf(), PLAIN, MAGIC, MAGIC + ByteArray(IV_LEN - 1))) {
            assertFalse(KeystoreCipher.isEncryptedBytes(bytes))
            assertThrows(IllegalArgumentException::class.java) { KeystoreCipher.decryptBytes(bytes) }
        }
        assertEquals(0, state.openCalls)
    }

    @Test
    fun remoteDefinitionDiskStoreUsesAuthenticatedEnvelopesAndPreservesThemDuringKeyFailure() = runBlocking {
        val temporary = TemporaryFolder().apply { create() }
        try {
            val key = RemoteAgentConfigKey(RemoteAgentConfigServer("host", 22, "user", "/home/user"),
                RemoteConnectionIdentity(mockk(), "/home/user"), "/project", RemoteAgentConfigProfile("a", 1),
                AgentConfigKind.SKILLS, "~/.aicode/skills", "/home/user/.aicode/skills")
            val bodies = mapOf("fixture/SKILL.md" to "合成技能正文")
            val manifest = bodies.mapValues { (_, text) ->
                val bytes = text.toByteArray()
                RemoteAgentConfigFingerprint(RemoteAgentConfigProtocol.sha256(bytes), bytes.size)
            }
            fun store() = RemoteAgentConfigDiskStore({ temporary.root })
            store().save(key, manifest, bodies) { it() }
            val record = temporary.root.listFiles()!!.single()
            val envelope = record.readBytes()
            assertTrue(KeystoreCipher.isEncryptedBytes(envelope))
            assertTrue(decryptWithJvm(envelope, TEST_KEY).decodeToString().endsWith(bodies.values.single()))
            state.failureStage = FailureStage.GET_KEY
            assertNull(store().load(key, manifest))
            store().save(key, manifest, bodies) { throw AssertionError("Unexpected publication without key") }
            assertArrayEquals(envelope, record.readBytes())
            state.failureStage = null
            assertEquals(bodies, store().load(key, manifest)?.bodies)
            assertEquals(0, state.generateCalls)
        } finally { temporary.delete() }
    }

    @Test
    fun providerRepositoryFlowSurvivesLookupFailureAndCanReadTheSameStoredEnvelopeAfterRecovery() = runBlocking {
        val encrypted = asString(existingEnvelope())
        val entity = AIProviderEntity(
            id = "synthetic-provider", name = "Synthetic provider", type = "OPENAI",
            apiKey = encrypted, baseUrl = "https://provider.example.test/v1", defaultModel = "synthetic-model"
        )
        val rows = MutableStateFlow(listOf(entity))
        val dao = mockk<AIProviderDao>()
        val database = mockk<AgentDatabase>()
        val plugins = mockk<PluginManager>()
        every { dao.getAllProviders() } returns rows
        every { plugins.snapshot } returns MutableStateFlow(PluginSnapshot())
        val repository = AIProviderRepositoryImpl(dao, database, javax.inject.Provider { plugins })
        val providers = repository.getAllProviders()
        state.failureStage = FailureStage.GET_KEY
        state.failure = NullPointerException("Synthetic provider lookup failure")
        val degraded = providers.first().single()
        assertEquals(entity.id, degraded.id)
        assertEquals("", degraded.apiKey)
        assertEquals(entity.defaultModel, degraded.selectedModel)
        state.failureStage = null
        state.certificateMetadataFault = true
        assertEquals(PLAIN_TEXT, providers.first().single().apiKey)
        assertSame(entity, rows.value.single())
        assertEquals(encrypted, rows.value.single().apiKey)
        assertSame(TEST_KEY, state.key)
        assertEquals(0, state.generateCalls)
        verify(exactly = 1) { dao.getAllProviders() }
        confirmVerified(dao)
        verify { database wasNot Called }
    }

    private fun assertEncryptionFailure(failure: RuntimeException) {
        val byteFailure = assertThrows(KeyStoreException::class.java) { KeystoreCipher.encryptBytes(PLAIN) }
        val stringFailure = assertThrows(KeyStoreException::class.java) { KeystoreCipher.encryptString(PLAIN_TEXT) }
        assertSame(failure, byteFailure.cause)
        assertSame(failure, stringFailure.cause)
    }

    private fun runtimeFailures() = listOf(
        ProviderException("Synthetic provider failure"),
        NullPointerException("Synthetic null provider value")
    )

    private fun existingEnvelope(plain: ByteArray = PLAIN): ByteArray {
        val iv = ByteArray(IV_LEN) { (it + 17).toByte() }
        val cipher = Cipher.getInstance(TRANSFORMATION, cipherProvider)
        cipher.init(Cipher.ENCRYPT_MODE, TEST_KEY, GCMParameterSpec(128, iv))
        return MAGIC + iv + cipher.doFinal(plain)
    }

    private fun decryptWithJvm(envelope: ByteArray, key: SecretKey): ByteArray {
        assertArrayEquals(MAGIC, envelope.copyOfRange(0, MAGIC.size))
        val cipher = Cipher.getInstance(TRANSFORMATION, cipherProvider)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.copyOfRange(MAGIC.size, MAGIC.size + IV_LEN)))
        return cipher.doFinal(envelope.copyOfRange(MAGIC.size + IV_LEN, envelope.size))
    }

    private fun asString(envelope: ByteArray) = STRING_PREFIX + Base64.getEncoder().encodeToString(envelope)

    private enum class FailureStage { OPEN, LOAD, GET_KEY, CONTAINS_ALIAS, GENERATOR_INIT, GENERATE }

    private class StoreState {
        var aliasPresent = true
        var key: Key? = TEST_KEY
        var certificateMetadataFault = false
        var failureStage: FailureStage? = null
        var failure: RuntimeException = ProviderException("Synthetic provider failure")
        var openCalls = 0
        var loadCalls = 0
        var getKeyCalls = 0
        var getEntryCalls = 0
        var certificateCalls = 0
        var deleteCalls = 0
        var setEntryCalls = 0
        var generatorInitCalls = 0
        var generateCalls = 0
        var generationSpec: KeyGenParameterSpec? = null

        fun failAt(stage: FailureStage) {
            if (failureStage == stage) throw failure
        }
    }

    private class FakeAndroidKeyStoreProvider(state: StoreState, generatorProvider: Provider) :
        Provider(PROVIDER, 1.0, "In-memory KeystoreCipher regression fixture") {
        init {
            putService(object : Service(
                this, "KeyStore", PROVIDER, FakeKeyStoreSpi::class.java.name, emptyList(), emptyMap()
            ) {
                override fun newInstance(constructorParameter: Any?): Any {
                    state.openCalls++
                    state.failAt(FailureStage.OPEN)
                    return FakeKeyStoreSpi(state)
                }
            })
            putService(object : Service(
                this, "KeyGenerator", "AES", FakeKeyGeneratorSpi::class.java.name, emptyList(), emptyMap()
            ) {
                override fun newInstance(constructorParameter: Any?): Any = FakeKeyGeneratorSpi(state, generatorProvider)
            })
        }
    }

    private class FakeKeyStoreSpi(private val state: StoreState) : KeyStoreSpi() {
        override fun engineLoad(stream: InputStream?, password: CharArray?) {
            assertNull(stream)
            assertNull(password)
            state.loadCalls++
            state.failAt(FailureStage.LOAD)
        }

        override fun engineGetKey(alias: String, password: CharArray?): Key? {
            assertEquals(ALIAS, alias)
            assertNull(password)
            state.getKeyCalls++
            state.failAt(FailureStage.GET_KEY)
            return if (state.aliasPresent) state.key else null
        }

        override fun engineGetEntry(alias: String, protection: KeyStore.ProtectionParameter?): KeyStore.Entry? {
            state.getEntryCalls++
            if (state.certificateMetadataFault) return super.engineGetEntry(alias, protection)
            return (engineGetKey(alias, null) as? SecretKey)?.let { KeyStore.SecretKeyEntry(it) }
        }

        override fun engineContainsAlias(alias: String): Boolean {
            assertEquals(ALIAS, alias)
            state.failAt(FailureStage.CONTAINS_ALIAS)
            return state.aliasPresent
        }

        override fun engineIsCertificateEntry(alias: String) = engineContainsAlias(alias) && state.certificateMetadataFault

        override fun engineIsKeyEntry(alias: String) = engineContainsAlias(alias) && state.key != null

        override fun engineGetCertificate(alias: String): Certificate? {
            assertEquals(ALIAS, alias)
            state.certificateCalls++
            return null
        }

        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCreationDate(alias: String): Date? = if (state.aliasPresent) Date(0) else null
        override fun engineGetCertificateAlias(certificate: Certificate?): String? = null
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(if (state.aliasPresent) listOf(ALIAS) else emptyList())
        override fun engineSize() = if (state.aliasPresent) 1 else 0

        override fun engineDeleteEntry(alias: String) {
            state.deleteCalls++
            throw AssertionError("KeystoreCipher must not delete existing aliases")
        }

        override fun engineSetKeyEntry(alias: String, key: Key?, password: CharArray?, chain: Array<out Certificate>?) {
            rejectEntryMutation()
        }

        override fun engineSetKeyEntry(alias: String, key: ByteArray?, chain: Array<out Certificate>?) {
            rejectEntryMutation()
        }

        override fun engineSetCertificateEntry(alias: String, certificate: Certificate?) {
            rejectEntryMutation()
        }

        override fun engineStore(stream: OutputStream?, password: CharArray?) {
            throw AssertionError("Fixture must never write a KeyStore to disk")
        }

        private fun rejectEntryMutation(): Nothing {
            state.setEntryCalls++
            throw AssertionError("KeystoreCipher must not replace existing entries")
        }
    }

    private class FakeKeyGeneratorSpi(private val state: StoreState, private val generatorProvider: Provider) : KeyGeneratorSpi() {
        override fun engineInit(parameters: AlgorithmParameterSpec?, random: SecureRandom?) {
            if (parameters !is KeyGenParameterSpec) throw InvalidAlgorithmParameterException("Expected KeyGenParameterSpec")
            state.generationSpec = parameters
            state.generatorInitCalls++
            state.failAt(FailureStage.GENERATOR_INIT)
        }

        override fun engineInit(random: SecureRandom?) {
            throw AssertionError("Expected explicit Android Keystore parameters")
        }

        override fun engineInit(keySize: Int, random: SecureRandom?) {
            throw AssertionError("Expected explicit Android Keystore parameters")
        }

        override fun engineGenerateKey(): SecretKey {
            state.generateCalls++
            state.failAt(FailureStage.GENERATE)
            assertNotNull(state.generationSpec)
            assertFalse("Existing aliases must never be regenerated", state.aliasPresent)
            val generator = KeyGenerator.getInstance("AES", generatorProvider)
            generator.init(requireNotNull(state.generationSpec).keySize)
            return generator.generateKey().also {
                state.key = it
                state.aliasPresent = true
            }
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "aicode_secret_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val STRING_PREFIX = "AICODEENC1:"
        const val IV_LEN = 12
        const val TAG_BYTES = 16
        const val PLAIN_TEXT = "synthetic-keystore-secret"
        val PLAIN = PLAIN_TEXT.toByteArray(Charsets.UTF_8)
        val MAGIC = "AICODEENC1\u0000".toByteArray(Charsets.US_ASCII)
        val TEST_KEY: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    }
}
