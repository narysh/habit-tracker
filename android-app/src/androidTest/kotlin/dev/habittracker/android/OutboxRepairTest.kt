package dev.habittracker.android

import android.Manifest
import android.os.Build
import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.ContextCompat
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.habittracker.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OutboxRepairTest {
    @get:Rule val compose=createEmptyComposeRule()
    private val app get()=ApplicationProvider.getApplicationContext<HabitApplication>()

    private fun account(): Session {
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(app,Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: SecurityException) {
                app.getSharedPreferences("reminder-settings",Context.MODE_PRIVATE).edit()
                    .putBoolean("notification-permission-prompt-shown",true).commit()
            }
        }
        val session=Api(TestServer.url).post<Credentials,Session>("/api/v1/auth/register",Credentials("${UUID.randomUUID()}@outbox.test","test-password-123"))
        app.preferences.save(session,TestServer.url)
        return session
    }

    @Test fun rejectedMutationIsNotRetriedUntilUserRequestsIt()=runBlocking(Dispatchers.IO) {
        val session=account();val repo=Repository(app,session,false);val id=UUID.randomUUID().toString()
        repo.save(TaskContent("Отклонённая задача"),id,notify=false)
        val original=requireNotNull(repo.dao.pending(id))
        repo.dao.pending(original.copy(error="Тестовая постоянная ошибка"))

        repo.synchronize()
        val stillRejected=requireNotNull(repo.dao.pending(id))
        assertEquals("Тестовая постоянная ошибка",stillRejected.error)
        assertTrue("Permanently rejected operations must stay out of the automatic send queue",repo.dao.pending().none { it.itemId==id })

        repo.retryRejected(id)
        val retried=requireNotNull(repo.dao.pending(id))
        assertNull(retried.error)
        assertNotEquals(WireJson.decodeFromString<Mutation>(original.operationJson).operationId,
            WireJson.decodeFromString<Mutation>(retried.operationJson).operationId)
        assertEquals("Отклонённая задача",WireJson.decodeFromString<Mutation>(retried.operationJson).content.title)
        repo.database.close()
    }

    @Test fun rejectionCanPreserveBothVersionsOrRestoreServerOrDeleteOnlyLocalCreate()=runBlocking(Dispatchers.IO) {
        val session=account();val repo=Repository(app,session,false);val api=Api(TestServer.url){session.token}

        val resolvedId=UUID.randomUUID().toString()
        val remote=api.post<Mutation,MutationResult>("/api/v1/mutations",Mutation(UUID.randomUUID().toString(),resolvedId,0,TaskContent("Серверная версия"))).item!!
        repo.synchronize()
        repo.save(TaskContent("Локальная версия"),resolvedId,notify=false)
        val pending=repo.dao.pending(resolvedId)!!
        repo.dao.pending(pending.copy(error="Некорректное изменение"))
        repo.moveRejectedToConflict(resolvedId)
        val conflict=repo.dao.conflict(resolvedId)!!
        assertEquals("Локальная версия",WireJson.decodeFromString<Item>(conflict.localJson).content.title)
        assertEquals("Серверная версия",WireJson.decodeFromString<Item>(requireNotNull(conflict.remoteJson)).content.title)
        assertNull(repo.dao.pending(resolvedId))
        repo.resolve(conflict,false)
        assertEquals(remote.content.title,WireJson.decodeFromString<Item>(repo.dao.item(resolvedId)!!.localJson).content.title)

        repo.save(TaskContent("Ещё одна локальная версия"),resolvedId,notify=false)
        repo.dao.pending(repo.dao.pending(resolvedId)!!.copy(error="Отклонено"))
        repo.discardRejected(resolvedId)
        assertEquals("Отмена правки должна восстановить серверные данные",remote.content.title,
            WireJson.decodeFromString<Item>(repo.dao.item(resolvedId)!!.localJson).content.title)
        assertNull(repo.dao.pending(resolvedId))

        val createToResolve=UUID.randomUUID().toString()
        repo.save(NoteContent("Созданная на телефоне заметка", "Без серверной версии"),createToResolve,notify=false)
        repo.dao.pending(repo.dao.pending(createToResolve)!!.copy(error="Отклонено"))
        repo.moveRejectedToConflict(createToResolve)
        val noRemote=repo.dao.conflict(createToResolve)!!
        assertNull(noRemote.remoteJson)
        repo.resolve(noRemote,false)
        assertNull("Явный выбор удалить локальную версию не должен оставлять скрытый tombstone",repo.dao.item(createToResolve))
        assertNull(repo.dao.conflict(createToResolve))

        val localCreate=UUID.randomUUID().toString()
        repo.save(NoteContent("Локальная заметка", "Сохранённое содержимое"),localCreate,notify=false)
        repo.dao.pending(repo.dao.pending(localCreate)!!.copy(error="Отклонено"))
        repo.discardRejected(localCreate)
        assertNull("Только локальная запись удаляется лишь после явного выбора пользователя",repo.dao.item(localCreate))
        assertNull(repo.dao.pending(localCreate))
        repo.database.close()
    }

    @Test fun rejectedUpdateCanBeResolvedFromTheMainScreen()=runBlocking(Dispatchers.IO) {
        val session=account();val repo=Repository(app,session,false);val api=Api(TestServer.url){session.token}
        val id=UUID.randomUUID().toString()
        val remote=api.post<Mutation,MutationResult>("/api/v1/mutations",Mutation(UUID.randomUUID().toString(),id,0,TaskContent("Версия сервера"))).item!!
        repo.synchronize()
        repo.save(TaskContent("Версия телефона"),id,notify=false)
        repo.dao.pending(repo.dao.pending(id)!!.copy(error="Сервер отклонил запись"))

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Нужно исправить · 1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Разобрать версии").performScrollTo().performClick()
            compose.waitUntil(10_000) { runBlocking(Dispatchers.IO) { repo.dao.conflict(id)!=null } }
            compose.onNodeWithText("Разобрать конфликт").performScrollTo().performClick()
            assertTrue(compose.onAllNodesWithText("Версия сервера",substring=true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(compose.onAllNodesWithText("Версия телефона",substring=true).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithText("Оставить сервер").performClick()
            compose.waitUntil(10_000) {
                runBlocking(Dispatchers.IO) {
                    repo.dao.conflict(id)==null && repo.dao.item(id)?.let { WireJson.decodeFromString<Item>(it.localJson).content.title==remote.content.title }==true
                }
            }
        }
        repo.database.close()
    }
}
