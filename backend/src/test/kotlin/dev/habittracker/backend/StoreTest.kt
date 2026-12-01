package dev.habittracker.backend

import dev.habittracker.shared.*
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StoreTest {
    private lateinit var postgres: EmbeddedPostgres
    private lateinit var store: Store
    @BeforeAll fun start() {
        postgres = testPostgresBuilder().setPort(0).start()
        store = Store(postgres.getJdbcUrl("postgres","postgres"),"postgres","")
    }
    @AfterAll fun stop() { if(::store.isInitialized) store.close(); if(::postgres.isInitialized) postgres.close() }
    private fun account() = store.register(Credentials("${UUID.randomUUID()}@test.invalid","test-password-123"))
    private fun mutation(content: Content = TaskContent("Проверить"),id: String = UUID.randomUUID().toString(),version: Long = 0) = Mutation(UUID.randomUUID().toString(),id,version,content)
    @Test fun `recovery code is one time and recovery revokes prior sessions`() {
        val email="${UUID.randomUUID()}@recovery.test"
        val original=store.register(Credentials(email,"old-password-123"))
        val oldCode=checkNotNull(original.recoveryCode)
        val secondSession=store.login(Credentials(email,"old-password-123"))
        assertFailsWith<ApiFailure> { store.issueRecoveryCode(original.userId,original.token,"wrong-password") }
        val rotated=store.issueRecoveryCode(original.userId,original.token,"old-password-123").code
        assertNotEquals(oldCode,rotated)
        assertFailsWith<ApiFailure> { store.recoverAccount(RecoveryRequest(email,oldCode,"new-password-123")) }

        val recovered=store.recoverAccount(RecoveryRequest(email,rotated,"new-password-123"))
        assertNotNull(recovered.recoveryCode)
        assertNull(store.authenticate(original.token))
        assertNull(store.authenticate(secondSession.token))
        assertEquals(email,store.login(Credentials(email,"new-password-123")).email)
        assertFailsWith<ApiFailure> { store.login(Credentials(email,"old-password-123")) }
        assertFailsWith<ApiFailure> { store.recoverAccount(RecoveryRequest(email,rotated,"another-password-123")) }
        assertEquals(email,checkNotNull(store.authenticate(recovered.token)).email)
    }
    @Test fun `MCP delete request waits for app approval and checks current version`() {
        val owner=account();val other=account()
        val item=store.mutate(owner.userId,mutation(TaskContent("Сохранить до подтверждения"))).item!!
        val operation=UUID.randomUUID().toString()
        val request=store.requestMcpDelete(owner.userId,item.id,item.version,operation)
        assertEquals("Сохранить до подтверждения",request.title)
        assertFalse(checkNotNull(store.get(owner.userId,item.id)).deleted)
        assertEquals(listOf(request),store.pendingMcpActions(owner.userId))
        assertTrue(store.pendingMcpActions(other.userId).isEmpty())
        assertEquals(request,store.requestMcpDelete(owner.userId,item.id,item.version,operation))
        assertFailsWith<ApiFailure> { store.requestMcpDelete(owner.userId,item.id,item.version+1,UUID.randomUUID().toString()) }

        val edited=store.mutate(owner.userId,mutation(TaskContent("Новая правка"),item.id,item.version)).item!!
        assertTrue(store.pendingMcpActions(owner.userId).isEmpty())
        assertFailsWith<ApiFailure> { store.approveMcpAction(owner.userId,request.id) }
        assertFalse(checkNotNull(store.get(owner.userId,item.id)).deleted)
        assertEquals("Новая правка",(checkNotNull(store.get(owner.userId,item.id)).content as TaskContent).title)
        assertFailsWith<ApiFailure> { store.approveMcpAction(other.userId,request.id) }

        val second=store.requestMcpDelete(owner.userId,item.id,edited.version,UUID.randomUUID().toString())
        assertEquals(second.copy(status="REJECTED"),store.rejectMcpAction(owner.userId,second.id))
        assertEquals(second.copy(status="REJECTED"),store.rejectMcpAction(owner.userId,second.id))
        assertFalse(checkNotNull(store.get(owner.userId,item.id)).deleted)
        val third=store.requestMcpDelete(owner.userId,item.id,edited.version,UUID.randomUUID().toString())
        store.approveMcpAction(owner.userId,third.id)
        assertTrue(checkNotNull(store.get(owner.userId,item.id)).deleted)
        assertEquals(third.copy(status="APPROVED"),store.approveMcpAction(owner.userId,third.id))

        val expiringItem=store.mutate(owner.userId,mutation(TaskContent("Не удалять по просроченному запросу"))).item!!
        val expiring=store.requestMcpDelete(owner.userId,expiringItem.id,expiringItem.version,UUID.randomUUID().toString())
        postgres.postgresDatabase.connection.use { c -> c.prepareStatement("UPDATE pending_mcp_deletes SET expires_at=now()-interval '1 second' WHERE id=?::uuid").use { p -> p.setString(1,expiring.id);assertEquals(1,p.executeUpdate()) } }
        val expired=assertFailsWith<ApiFailure> { store.approveMcpAction(owner.userId,expiring.id) }
        assertEquals(410,expired.status)
        assertFalse(checkNotNull(store.get(owner.userId,expiringItem.id)).deleted)
        assertTrue(store.pendingMcpActions(owner.userId).none { it.id==expiring.id })
    }
    @Test fun `MCP approval payload retention scrubs old terminal actions in bounded batches`() {
        val owner=account()
        val approvedItem=store.mutate(owner.userId,mutation(TaskContent("Approved secret"))).item!!
        val approvedOperation=UUID.randomUUID().toString()
        val approved=store.requestMcpDelete(owner.userId,approvedItem.id,approvedItem.version,approvedOperation)
        store.approveMcpAction(owner.userId,approved.id)

        val note=store.mutate(owner.userId,mutation(NoteContent("Private note","Original private text"))).item!!
        val proposed=NoteContent("Private note","Replacement")
        val updateOperation=UUID.randomUUID().toString()
        val rejected=store.requestMcpUpdate(owner.userId,note.id,note.version,updateOperation,proposed)
        store.rejectMcpAction(owner.userId,rejected.id)

        val expiredItem=store.mutate(owner.userId,mutation(TaskContent("Expired secret"))).item!!
        val expired=store.requestMcpDelete(owner.userId,expiredItem.id,expiredItem.version,UUID.randomUUID().toString())
        val stillPendingItem=store.mutate(owner.userId,mutation(TaskContent("Still pending"))).item!!
        val stillPending=store.requestMcpDelete(owner.userId,stillPendingItem.id,stillPendingItem.version,UUID.randomUUID().toString())
        postgres.postgresDatabase.connection.use { c ->
            c.prepareStatement("UPDATE pending_mcp_deletes SET created_at=now()-INTERVAL '8 days' WHERE id=?::uuid").use { p ->
                for(id in listOf(approved.id,rejected.id,expired.id,stillPending.id)) { p.setString(1,id);p.addBatch() }
                p.executeBatch()
            }
            c.prepareStatement("UPDATE pending_mcp_deletes SET expires_at=now()-INTERVAL '1 second' WHERE id=?::uuid").use { p ->
                p.setString(1,expired.id);assertEquals(1,p.executeUpdate())
            }
            c.prepareStatement("UPDATE pending_mcp_deletes SET expires_at=now()+INTERVAL '30 days' WHERE id=?::uuid").use { p ->
                p.setString(1,stillPending.id);assertEquals(1,p.executeUpdate())
            }
        }

        assertEquals(2,store.purgeMcpActionPayloads(limit=2))
        assertEquals(1,store.purgeMcpActionPayloads(limit=2))
        assertEquals(0,store.purgeMcpActionPayloads(limit=2))
        postgres.postgresDatabase.connection.use { c ->
            c.prepareStatement("SELECT id::text,status,original_content::text,proposed_content::text FROM pending_mcp_deletes WHERE id=ANY(?::uuid[])").use { p ->
                p.setArray(1,c.createArrayOf("uuid",arrayOf(approved.id,rejected.id,expired.id,stillPending.id)))
                p.executeQuery().use { r ->
                    val records=buildMap { while(r.next()) put(r.getString("id"),listOf(r.getString("status"),r.getString("original_content"),r.getString("proposed_content"))) }
                    assertEquals(listOf("APPROVED",null,null),records[approved.id])
                    assertEquals(listOf("REJECTED",null,null),records[rejected.id])
                    assertEquals(listOf("EXPIRED",null,null),records[expired.id])
                    assertEquals("PENDING",records[stillPending.id]?.get(0))
                    assertNotNull(records[stillPending.id]?.get(1))
                }
            }
        }
        assertTrue(store.pendingMcpActions(owner.userId).any { it.id==stillPending.id })
        assertEquals(approved.id,store.requestMcpDelete(owner.userId,approvedItem.id,approvedItem.version,approvedOperation).id)
        assertFailsWith<ApiFailure> { store.requestMcpUpdate(owner.userId,note.id,note.version,updateOperation,proposed) }
    }
    @Test fun `failed upload cleanup remains queued if account was deleted`() {
        val owner=account()
        store.deleteAccount(owner.userId,owner.token)
        val key=UUID.randomUUID().toString()
        store.queueAttachmentCleanup(owner.userId,key,123L)
        postgres.postgresDatabase.connection.use { c -> c.prepareStatement("SELECT user_id::text,size_bytes FROM account_file_purge WHERE storage_key=?").use { p ->
            p.setString(1,key);p.executeQuery().use { r -> assertTrue(r.next());assertEquals(owner.userId,r.getString(1));assertEquals(123L,r.getLong(2)) }
        } }
        val storage=LocalFilesystemAttachmentStorage(Files.createTempDirectory("orphan-upload-cleanup-"))
        try {
            assertTrue(store.purgeDeletedAccountFiles(storage)>=1)
            postgres.postgresDatabase.connection.use { c -> c.prepareStatement("SELECT 1 FROM account_file_purge WHERE storage_key=?").use { p -> p.setString(1,key);p.executeQuery().use { assertFalse(it.next()) } } }
        } finally { storage.close() }
    }
    @Test fun `rate limits survive backend restart and discard expired windows`() {
        repeat(3) { store.checkRateLimit("192.0.2.1", 3) }
        assertFailsWith<ApiFailure> { store.checkRateLimit("192.0.2.1", 3) }
        Store(postgres.getJdbcUrl("postgres","postgres"), "postgres", "").use { restarted ->
            assertFailsWith<ApiFailure> { restarted.checkRateLimit("192.0.2.1", 3) }
            restarted.checkRateLimit("192.0.2.2", 3)
            postgres.postgresDatabase.connection.use { connection ->
                connection.prepareStatement("UPDATE rate_limit_windows SET window_started_at=now()-INTERVAL '3 minutes' WHERE key_hash=?").use {
                    it.setString(1, digest("192.0.2.1")); assertEquals(1, it.executeUpdate())
                }
            }
            assertEquals(1, restarted.purgeExpiredRateLimits())
            restarted.checkRateLimit("192.0.2.1", 3)
        }
    }
    @Test fun `OAuth refresh is single use bound to client and revoked with access token`() {
        val user=account()
        val token=store.issueOAuth(Identity(user.userId,user.email,setOf("tracker:read")),"client","https://resource/mcp")
        assertFails {store.refreshOAuth(token.refreshToken,"other","https://resource/mcp")}
        val renewed=store.refreshOAuth(token.refreshToken,"client","https://resource/mcp")
        assertNull(store.authenticate(token.accessToken))
        assertEquals(setOf("tracker:read"),store.authenticate(renewed.accessToken)!!.scopes)
        assertFails {store.refreshOAuth(token.refreshToken,"client","https://resource/mcp")}
        store.revoke(renewed.accessToken)
        assertFails {store.refreshOAuth(renewed.refreshToken,"client","https://resource/mcp")}
    }
    @Test fun `accounts authenticate isolate data and revoke access`() {
        val alice = account(); val bob = account()
        assertNotNull(store.authenticate(alice.token))
        assertFails { store.login(Credentials(alice.email,"wrong-password")) }
        val item = store.mutate(alice.userId,mutation()).item!!
        assertNull(store.get(bob.userId,item.id)); assertTrue(store.list(bob.userId).isEmpty())
        assertEquals(item.id,store.list(alice.userId).single().id)
        store.revoke(alice.token); assertNull(store.authenticate(alice.token)); assertNotNull(store.authenticate(bob.token))
    }
    @Test fun `account deletion persists retryable purge jobs for all owned attachments`() {
        val owner = account()
        val other = account()
        val dir = Files.createTempDirectory("habit-deletion-")
        val storage = LocalFilesystemAttachmentStorage(dir)
        fun noteWithFile(userId: String, key: String): Attachment {
            val fileId = UUID.randomUUID().toString()
            val note = mutation(NoteContent("Файл", attachmentIds = listOf(fileId)))
            store.mutate(userId, note)
            return Attachment(fileId, note.itemId, "note.txt", "text/plain", 1).also {
                store.saveAttachment(userId, it, key, "hash")
            }
        }
        val retry = dir.resolve(UUID.randomUUID().toString())
        val ready = dir.resolve(UUID.randomUUID().toString())
        val kept = dir.resolve(UUID.randomUUID().toString())
        val blockedFile = retry.resolve("actively-used")
        try {
            Files.createDirectory(retry)
            Files.writeString(blockedFile, "simulate a failed delete")
            Files.writeString(ready, "a")
            Files.writeString(kept, "b")
            val retryAttachment = noteWithFile(owner.userId, retry.fileName.toString())
            noteWithFile(owner.userId, ready.fileName.toString())
            val keptAttachment = noteWithFile(other.userId, kept.fileName.toString())

            store.deleteAccount(owner.userId, owner.token)
            assertNull(store.attachment(owner.userId, retryAttachment.id))
            assertNotNull(store.attachment(other.userId, keptAttachment.id))
            assertTrue(store.purgeDeletedAccountFiles(storage) >= 2)
            assertFalse(Files.exists(ready))
            assertTrue(Files.exists(retry))
            assertEquals(0, store.purgeDeletedAccountFiles(storage))

            Files.delete(blockedFile)
            postgres.postgresDatabase.connection.use { connection ->
                connection.prepareStatement("UPDATE account_file_purge SET next_attempt_at=now() WHERE storage_key=?").use {
                    it.setString(1, retry.fileName.toString())
                    assertEquals(1, it.executeUpdate())
                }
            }
            Store(postgres.getJdbcUrl("postgres","postgres"), "postgres", "").use { restarted ->
                assertEquals(1, restarted.purgeDeletedAccountFiles(storage))
                assertEquals(0, restarted.purgeDeletedAccountFiles(storage))
            }
            assertFalse(Files.exists(retry))
            assertEquals("b", Files.readString(kept))
        } finally {
            Files.deleteIfExists(blockedFile)
            Files.deleteIfExists(retry)
            Files.deleteIfExists(ready)
            Files.deleteIfExists(kept)
            Files.deleteIfExists(dir)
        }
    }
    @Test fun `unlinked and deleted note attachments are queued and removed without touching another account`() {
        val owner = account()
        val other = account()
        val dir = Files.createTempDirectory("habit-attachment-gc-")
        val storage = LocalFilesystemAttachmentStorage(dir)
        fun noteWithFile(userId: String, key: String): Pair<Item,Attachment> {
            val fileId = UUID.randomUUID().toString()
            val item = store.mutate(userId, mutation(NoteContent("Файл", attachmentIds = listOf(fileId)))).item!!
            val attachment = Attachment(fileId, item.id, "note.txt", "text/plain", 1)
            store.saveAttachment(userId, attachment, key, "test-hash")
            Files.writeString(dir.resolve(key), "x")
            return item to attachment
        }
        val removedKey = UUID.randomUUID().toString()
        val keptKey = UUID.randomUUID().toString()
        val deletedKey = UUID.randomUUID().toString()
        val (note, removed) = noteWithFile(owner.userId, removedKey)
        val (deletedNote, deleted) = noteWithFile(owner.userId, deletedKey)
        val (_, kept) = noteWithFile(other.userId, keptKey)
        try {
            assertEquals(listOf(removed), store.attachments(owner.userId, note.id))
            store.mutate(owner.userId, Mutation(UUID.randomUUID().toString(), note.id, note.version, NoteContent("Файл")))
            assertTrue(store.attachments(owner.userId, note.id).isEmpty())
            assertNull(store.attachment(owner.userId, removed.id))
            assertEquals(1, store.queueUnlinkedAttachmentFiles())
            assertNull(store.attachment(owner.userId, removed.id))
            assertNotNull(store.attachment(other.userId, kept.id))
            assertTrue(store.purgeDeletedAccountFiles(storage) >= 1)
            assertFalse(Files.exists(dir.resolve(removed.id)))
            assertTrue(Files.exists(dir.resolve(keptKey)))

            store.mutate(owner.userId, Mutation(UUID.randomUUID().toString(), deletedNote.id, deletedNote.version, deletedNote.content, deleted = true))
            assertTrue(store.attachments(owner.userId, deletedNote.id).isEmpty())
            assertEquals(1, store.queueUnlinkedAttachmentFiles())
            assertTrue(store.purgeDeletedAccountFiles(storage) >= 1)
            assertFalse(Files.exists(dir.resolve(deletedKey)))
        } finally {
            Files.deleteIfExists(dir.resolve(removedKey))
            Files.deleteIfExists(dir.resolve(deletedKey))
            Files.deleteIfExists(dir.resolve(keptKey))
            Files.deleteIfExists(dir)
        }
    }

    @Test fun `attachment quota counts unlinked blobs until purge and is atomic per account`() {
        val limited = Store(postgres.getJdbcUrl("postgres", "postgres"), "postgres", "", attachmentQuotaBytes = 4)
        val storageDir=Files.createTempDirectory("habit-quota-purge-")
        val storage=LocalFilesystemAttachmentStorage(storageDir)
        var owner: Session? = null
        var other: Session? = null
        try {
            val testOwner = limited.register(Credentials("${UUID.randomUUID()}@quota.test.invalid", "test-password-123"))
            val testOther = limited.register(Credentials("${UUID.randomUUID()}@quota.test.invalid", "test-password-123"))
            owner = testOwner
            other = testOther
            val firstId = UUID.randomUUID().toString()
            val secondId = UUID.randomUUID().toString()
            val thirdId = UUID.randomUUID().toString()
            val content = NoteContent("Quota test", attachmentIds = listOf(firstId, secondId, thirdId))
            val note = limited.mutate(testOwner.userId, mutation(content)).item!!
            val first = Attachment(firstId, note.id, "first.txt", "text/plain", 3)
            val second = Attachment(secondId, note.id, "second.txt", "text/plain", 3)
            val third = Attachment(thirdId, note.id, "third.txt", "text/plain", 3)
            val firstKey = UUID.randomUUID().toString()
            assertEquals(firstKey, limited.saveAttachment(testOwner.userId, first, firstKey, "first-hash"))
            assertEquals(firstKey, limited.saveAttachment(testOwner.userId, first, UUID.randomUUID().toString(), "first-hash"))
            val updated = limited.mutate(testOwner.userId, mutation(content.copy(attachmentIds = listOf(secondId, thirdId)), note.id, note.version)).item!!
            assertEquals(1,limited.queueUnlinkedAttachmentFiles())
            val firstPurge=postgres.postgresDatabase.connection.use { connection ->
                connection.prepareStatement("SELECT user_id::text,size_bytes FROM account_file_purge WHERE storage_key=?").use { statement ->
                    statement.setString(1,firstKey)
                    statement.executeQuery().use { rows -> check(rows.next()); rows.getString(1) to rows.getLong(2) }
                }
            }
            assertEquals(testOwner.userId,firstPurge.first)
            assertEquals(3,firstPurge.second)
            assertFailsWith<ApiFailure> {
                limited.saveAttachment(testOwner.userId,second,UUID.randomUUID().toString(),"must-wait-for-purge")
            }.also { assertEquals(413,it.status) }
            assertEquals(1,limited.purgeDeletedAccountFiles(storage))

            val attempts = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            try {
                val uploads = listOf(second, third).mapIndexed { index, attachment ->
                    attempts.submit<Boolean> {
                        start.await()
                        try {
                            limited.saveAttachment(testOwner.userId, attachment, UUID.randomUUID().toString(), "hash-$index")
                            true
                        } catch (failure: ApiFailure) {
                            assertEquals(413, failure.status)
                            false
                        }
                    }
                }
                start.countDown()
                val results = uploads.map { it.get(10, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it })
                assertEquals(1, results.count { !it })
                val failed = if (results[0]) third else second
                limited.mutate(testOwner.userId, mutation(content.copy(attachmentIds = listOf(failed.id)), note.id, updated.version))
                assertEquals(1,limited.queueUnlinkedAttachmentFiles())
                assertFailsWith<ApiFailure> {
                    limited.saveAttachment(testOwner.userId,failed,UUID.randomUUID().toString(),"must-not-bypass-purge")
                }.also { assertEquals(413,it.status) }
                assertEquals(1,limited.purgeDeletedAccountFiles(storage))
                val key = UUID.randomUUID().toString()
                assertEquals(key, limited.saveAttachment(testOwner.userId, failed, key, "retried-after-release"))
                assertEquals(1, limited.attachments(testOwner.userId, note.id).size)
                assertEquals(failed.id, limited.attachments(testOwner.userId, note.id).single().id)
            } finally {
                attempts.shutdownNow()
            }

            val otherNote = limited.mutate(testOther.userId, mutation(NoteContent("Other account", attachmentIds = listOf(UUID.randomUUID().toString())))).item!!
            val otherId = (otherNote.content as NoteContent).attachmentIds.single()
            val otherAttachment = Attachment(otherId, otherNote.id, "other.txt", "text/plain", 4)
            assertEquals("other-account-key", limited.saveAttachment(testOther.userId, otherAttachment, "other-account-key", "other-hash"))
        } finally {
            owner?.let { runCatching { limited.deleteAccount(it.userId, it.token) } }
            other?.let { runCatching { limited.deleteAccount(it.userId, it.token) } }
            storageDir.toFile().deleteRecursively()
            limited.close()
        }
    }
    @Test fun `a concurrent OAuth refresh cannot leave valid credentials after account deletion`() {
        val owner = account()
        val identity = checkNotNull(store.authenticate(owner.token))
        val grant = store.issueOAuth(identity, "client", "https://resource/mcp")
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val refresh = executor.submit<OAuthTokens?> {
                start.await()
                try {
                    store.refreshOAuth(grant.refreshToken, "client", "https://resource/mcp")
                } catch (failure: ApiFailure) {
                    assertEquals(401, failure.status)
                    null
                }
            }
            val deletion = executor.submit {
                start.await()
                store.deleteAccount(owner.userId, owner.token)
            }
            start.countDown()
            deletion.get(10, TimeUnit.SECONDS)
            val rotated = refresh.get(10, TimeUnit.SECONDS)
            assertNull(store.authenticate(grant.accessToken))
            rotated?.let {
                assertNull(store.authenticate(it.accessToken))
                assertFailsWith<ApiFailure> { store.refreshOAuth(it.refreshToken, "client", "https://resource/mcp") }
            }
        } finally {
            executor.shutdownNow()
        }
    }
    @Test fun `a concurrent refresh cannot survive revoke all sessions`() {
        val owner=account()
        val grant=store.issueOAuth(checkNotNull(store.authenticate(owner.token)),"client","https://resource/mcp")
        val executor=Executors.newFixedThreadPool(2)
        val start=CountDownLatch(1)
        try {
            val refresh=executor.submit<OAuthTokens?> {
                start.await()
                try { store.refreshOAuth(grant.refreshToken,"client","https://resource/mcp") }
                catch (_: ApiFailure) { null }
            }
            val revoke=executor.submit {
                start.await()
                store.revokeAll(owner.userId)
            }
            start.countDown()
            revoke.get(10,TimeUnit.SECONDS)
            val rotated=refresh.get(10,TimeUnit.SECONDS)
            assertNull(store.authenticate(grant.accessToken))
            rotated?.let {
                assertNull(store.authenticate(it.accessToken))
                assertFailsWith<ApiFailure> { store.refreshOAuth(it.refreshToken,"client","https://resource/mcp") }
            }
        } finally {
            executor.shutdownNow()
        }
    }
    @Test fun `operation replay is persistent and mismatched reuse fails`() {
        val user = account(); val operation = mutation()
        val first = store.mutate(user.userId,operation)
        assertEquals(first,store.mutate(user.userId,operation))
        assertEquals(1,store.list(user.userId).size)
        assertFails { store.mutate(user.userId,operation.copy(content=TaskContent("Другой текст"))) }
    }
    @Test fun `concurrent writers produce one update and one conflict without losing versions`() {
        val user = account(); val original = store.mutate(user.userId,mutation()).item!!
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map { index -> executor.submit<MutationResult> { store.mutate(user.userId,mutation(TaskContent("edit $index"),original.id,original.version)) } }
            val results = futures.map { it.get() }
            assertEquals(1,results.count { it.status == MutationStatus.APPLIED })
            assertEquals(1,results.count { it.status == MutationStatus.CONFLICT })
            assertEquals(2,store.get(user.userId,original.id)!!.version)
        } finally { executor.shutdownNow() }
    }
    @Test fun `sync pages changes and preserves tombstones`() {
        val user = account(); val original = store.mutate(user.userId,mutation()).item!!
        val initial = store.sync(user.userId,SyncRequest())
        assertEquals(1,initial.changes.size)
        val deletion = mutation(original.content,original.id,1).copy(deleted=true)
        val after = store.sync(user.userId,SyncRequest(listOf(deletion),initial.nextCursor))
        assertTrue(after.changes.single().deleted)
        assertTrue(store.sync(user.userId,SyncRequest(cursor=after.nextCursor)).changes.isEmpty())
        val offlineDeleted=mutation(TaskContent("Удалено до первой синхронизации")).copy(deleted=true)
        assertTrue(store.mutate(user.userId,offlineDeleted).item!!.deleted)
    }
    @Test fun `habit mark requires owned habit canonical id and nonfuture scheduled day`() {
        val user = account(); val today = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
        val habit = store.mutate(user.userId,mutation(HabitContent("Бег",startsOn=today.minusDays(7).toString()))).item!!
        val mark = mutation(HabitMarkContent(habit.id,today.toString()),markId(habit.id,today))
        assertEquals(MutationStatus.APPLIED,store.mutate(user.userId,mark).status)
        assertFails { store.mutate(user.userId,mutation(HabitMarkContent(habit.id,today.plusDays(1).toString()),markId(habit.id,today.plusDays(1)))) }
        assertFails { store.mutate(account().userId,mutation(HabitMarkContent(habit.id,today.toString()),markId(habit.id,today))) }
    }
}
