package dev.habittracker.android

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.*
import dev.habittracker.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.content.Intent
import java.security.SecureRandom
import java.util.Base64
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppViewModel(application: Application) : AndroidViewModel(application) {
    val app=application as HabitApplication
    private val repository=MutableStateFlow(app.repository())
    val session=MutableStateFlow(app.preferences.current())
    val recoveryCode=MutableStateFlow<String?>(null)
    val items=repository.flatMapLatest { it?.items ?: flowOf(emptyList()) }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),emptyList())
    val conflicts=repository.flatMapLatest { it?.conflicts ?: flowOf(emptyList()) }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),emptyList())
    val files=repository.flatMapLatest { it?.files ?: flowOf(emptyList()) }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),emptyList())
    val errors=repository.flatMapLatest { it?.errors ?: flowOf(emptyList()) }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),emptyList())
    val pendingCount=repository.flatMapLatest { it?.dao?.observePendingCount() ?: flowOf(0) }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(0),0)
    val message=MutableStateFlow<String?>(null)
    val authError=MutableStateFlow<String?>(null)
    val busy=MutableStateFlow(false)
    val importedTab=MutableStateFlow<Int?>(null)
    val failedAutoSaveDraftIds=MutableStateFlow<Set<String>>(emptySet())
    val syncStatus=MutableStateFlow("Подключение…")
    val reauthenticationRequired=MutableStateFlow(false)
    val serverUrl=MutableStateFlow(app.preferences.url())
    val providers=MutableStateFlow<List<SocialProviderInfo>>(emptyList())
    val socialBusy=MutableStateFlow(false)
    val backupPreview=MutableStateFlow<BackupPreview?>(null)
    val reminderSettings=MutableStateFlow(Reminders.settings(app))
    val pendingMcpActions=MutableStateFlow<List<PendingMcpAction>>(emptyList())
    private var socialJob: Job?=null
    init {
        if(session.value!=null) { periodic(); synchronize() }
        viewModelScope.launch {
            combine(app.shareInbox.drafts,session) { drafts,activeSession ->
                val currentUrl=app.preferences.url().trimEnd('/')
                drafts.firstOrNull {
                    it.linkImport && it.autoSave && activeSession!=null && it.ownerUserId==activeSession.userId &&
                        it.ownerServerUrl?.trimEnd('/')==currentUrl && it.id !in failedAutoSaveDraftIds.value
                }
            }.distinctUntilChangedBy { it?.id }
                .collect { draft ->
                    if(draft!=null) acceptShare(
                        draft,
                        draft.task!=null,
                        after={ importedTab.value=when { draft.task!=null -> 1; draft.habit!=null -> 2; else -> 3 } },
                        requireMatchingOwner=true,
                    )
                }
        }
    }
    fun consumeImportedTab() { importedTab.value=null }
    private fun clearPrivatePreviewForAccountChange(newUserId: String,newServerUrl: String) {
        if(session.value?.userId!=newUserId || app.preferences.url().trimEnd('/')!=newServerUrl.trimEnd('/')) {
            backupPreview.value?.archive?.delete()
            backupPreview.value=null
        }
    }
    suspend fun findServer(forceDiscovery: Boolean=false) {
        try {
            syncStatus.value="Проверяем сервер…"
            val url=prepareConnection(forceDiscovery=forceDiscovery)
            syncStatus.value=if(url.isBlank()) "Адрес сервера не найден" else "Сервер доступен"
        }
        catch(e: java.io.IOException) { syncStatus.value="Нет связи с сервером. Повторим автоматически." }
        catch(e: IllegalArgumentException) { syncStatus.value=e.message ?: "Ошибка адреса сервера" }
    }
    fun retryServerConnection() = action {
        busy.value=true
        try { findServer(forceDiscovery=true) } finally { busy.value=false }
    }
    private suspend fun prepareConnection(refreshProviders: Boolean = true,forceDiscovery: Boolean=false): String = withContext(Dispatchers.IO) {
        val url=app.resolveAccountServer(forceDiscovery) ?: serverUrl.value
        if(url.isNotBlank()) {
            repository.value=app.repository()
            serverUrl.value=url
            if(refreshProviders) {
                val account=app.preferences.current()
                providers.value=Api(url) { account?.let { app.preferences.tokenFor(it.userId,url) } }.get("/api/v1/auth/social/providers")
            }
        }
        url
    }
    fun automaticConnection(enabled: Boolean) {
        if (!enabled || app.preferences.current() == null) {
            app.preferences.automatic(enabled)
            action { prepareConnection() }
        } else {
            action {
                app.preferences.automatic(true, app.discovery.resolve())
                prepareConnection()
            }
        }
    }
    fun manualAddress(url: String) { serverUrl.value=url }
    fun socialLogin(provider: String,link: Boolean=false) {
        if(socialBusy.value) return
        socialBusy.value=true
        socialJob=viewModelScope.launch(Dispatchers.IO) {
            try {
                val automatic=app.preferences.automatic()
                val linkedUserId=if(link) requireNotNull(session.value).userId else null
                val url=prepareConnection()
                val api=Api(url) { linkedUserId?.let { app.preferences.tokenFor(it,url) } }
                val verifier=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also {SecureRandom().nextBytes(it)})
                val challenge=Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
                val attempt=api.post<SocialStart,SocialAttempt>("/api/v1/auth/social/start",SocialStart(provider,challenge,link))
                withContext(Dispatchers.Main) { app.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(attempt.authorizationUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                repeat(150) {
                    delay(2000)
                    val result=api.post<SocialPoll,SocialResult>("/api/v1/auth/social/poll",SocialPoll(attempt.id,verifier))
                    currentCoroutineContext().ensureActive()
                    when(result.status) {
                        "DONE"->{val signedIn=requireNotNull(result.session);clearPrivatePreviewForAccountChange(signedIn.userId,url);app.preferences.save(signedIn,url,automatic=automatic);repository.value=app.repository();session.value=signedIn;periodic();refreshFromServer();return@launch}
                        "LINKED"->{prepareConnection();message.value="Способ входа привязан";return@launch}
                        "FAILED"->throw IllegalStateException(result.message ?: "Вход отменён")
                    }
                }
                message.value="Время ожидания входа истекло. Попробуй снова."
            } catch(e: CancellationException) { throw e }
              catch(e: Exception) { message.value=e.message ?: "Не удалось войти" }
            finally {socialBusy.value=false}
        }
    }
    fun cancelSocialLogin() { socialJob?.cancel();socialBusy.value=false }
    suspend fun chatGptConnection(account: Session): ChatGptConnection = withContext(Dispatchers.IO) {
        chatGptLinkApi(account).get("/api/v1/account/chatgpt")
    }
    suspend fun disconnectChatGpt(account: Session) = withContext(Dispatchers.IO) {
        chatGptLinkApi(account).request("/api/v1/account/chatgpt", "DELETE")
        Unit
    }
    suspend fun previewChatGptLink(code: String, account: Session): ChatGptLinkPreview = withContext(Dispatchers.IO) {
        chatGptLinkApi(account).post("/api/v1/account/chatgpt/preview", ChatGptLinkRequest(code))
    }
    suspend fun approveChatGptLink(code: String, account: Session) = withContext(Dispatchers.IO) {
        val body = WireJson.encodeToString(ChatGptLinkRequest(code)).encodeToByteArray()
        chatGptLinkApi(account).request("/api/v1/account/chatgpt/approve", "POST", body)
        Unit
    }
    private fun chatGptLinkApi(account: Session): Api {
        val endpoint = app.preferences.url()
        require(Uri.parse(endpoint).scheme == "https") { "Для подключения ChatGPT нужен HTTPS-сервер Habit Tracker" }
        return Api(endpoint) {
            check(app.preferences.tokenFor(account.userId,endpoint) == account.token) { "Аккаунт или сервер изменился. Начни подключение заново." }
            account.token
        }
    }
    private fun action(block: suspend ()->Unit) { viewModelScope.launch(Dispatchers.IO) { try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { message.value=e.message ?: "Не удалось выполнить действие" } } }
    fun changeServer(url: String,password: String,after: ()->Unit) {
        busy.value=true
        action {
            try {
                val normalized=url.trim().trimEnd('/')
                val email=requireNotNull(session.value).email
                val result=Api(normalized).post<Credentials,Session>("/api/v1/auth/login",Credentials(email,password))
                app.preferences.reconnect(result,normalized)
                backupPreview.value?.archive?.delete(); backupPreview.value=null
                serverUrl.value=normalized
                repository.value=app.repository(); session.value=result
                periodic(); refreshFromServer()
                withContext(Dispatchers.Main) { after() }
            } finally { busy.value=false }
        }
    }
    fun login(url: String,email: String,password: String,register: Boolean) {
        busy.value=true
        authError.value=null
        action {
            try {
                val automatic=app.preferences.automatic()
                val normalized=(if(automatic) prepareConnection() else url).trim().trimEnd('/')
                val result=Api(normalized).post<Credentials,Session>("/api/v1/auth/${if(register) "register" else "login"}",Credentials(email.trim(),password))
                UUID.fromString(result.userId)
                val sanitized=result.copy(recoveryCode=null)
                clearPrivatePreviewForAccountChange(result.userId,normalized)
                app.preferences.save(sanitized,normalized,automatic=automatic)
                repository.value=app.repository(); session.value=sanitized; recoveryCode.value=if(register) result.recoveryCode else null
                if(register && result.recoveryCode==null) message.value="Сервер создал аккаунт, но не выдал код восстановления. Войди в аккаунт и выпусти код в настройках."
                periodic(); synchronize()
            } catch(e: CancellationException) {
                throw e
            } catch(e: Exception) {
                authError.value=e.message ?: "Не удалось войти в аккаунт"
            } finally { busy.value=false }
        }
    }
    fun recoverAccount(url: String,email: String,code: String,newPassword: String) {
        busy.value=true
        authError.value=null
        action {
            try {
                val automatic=app.preferences.automatic()
                val normalized=(if(automatic) prepareConnection() else url).trim().trimEnd('/')
                val result=Api(normalized).post<RecoveryRequest,Session>("/api/v1/auth/recover",RecoveryRequest(email.trim(),code.trim(),newPassword))
                UUID.fromString(result.userId)
                val sanitized=result.copy(recoveryCode=null)
                clearPrivatePreviewForAccountChange(result.userId,normalized)
                app.preferences.save(sanitized,normalized,automatic=automatic)
                serverUrl.value=normalized;repository.value=app.repository();session.value=sanitized;recoveryCode.value=result.recoveryCode
                periodic();synchronize()
            } catch(e: CancellationException) { throw e }
              catch(e: Exception) { authError.value=e.message ?: "Не удалось восстановить аккаунт" }
            finally { busy.value=false }
        }
    }
    fun requestRecoveryCode(currentPassword: String,after: ()->Unit = {}) = action {
        busy.value=true
        try {
            val account=requireNotNull(session.value) { "Сначала войди в аккаунт" }
            val response=Api(app.preferences.url()) { account.token }.post<RecoveryCodeRequest,RecoveryCodeResponse>(
                "/api/v1/account/recovery-code",RecoveryCodeRequest(currentPassword)
            )
            recoveryCode.value=response.code
            withContext(Dispatchers.Main) { after() }
        } finally { busy.value=false }
    }
    fun dismissRecoveryCode() { recoveryCode.value=null }
    private fun periodic() {
        val work=PeriodicWorkRequestBuilder<SyncWorker>(15,TimeUnit.MINUTES).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork("account-sync",ExistingPeriodicWorkPolicy.UPDATE,work)
    }
    fun synchronize() = action {
        busy.value=true
        try { refreshFromServer() }
        finally { busy.value=false }
    }
    suspend fun refreshFromServer() = withContext(Dispatchers.IO) {
        try {
            prepareConnection(refreshProviders=false)
            repository.value?.synchronize()
            refreshPendingMcpActions()
            reauthenticationRequired.value=false
            syncStatus.value="Синхронизировано · ${java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))}"
        } catch(e: NetworkFailure) {
            reauthenticationRequired.value=e.status==401
            syncStatus.value=if(e.status==401) "Нужно войти снова — данные на телефоне сохранены" else "Ошибка сервера: ${e.status}"
        } catch (_: java.io.IOException) { syncStatus.value="Нет связи — изменения сохранены на телефоне" }
    }
    suspend fun refreshPendingMcpActions() = withContext(Dispatchers.IO) {
        val account=session.value ?: run { pendingMcpActions.value=emptyList();return@withContext }
        val endpoint=app.preferences.url().trimEnd('/')
        try {
            val result=Api(endpoint) {
                check(app.preferences.tokenFor(account.userId,endpoint)==account.token) { "Аккаунт или сервер изменился" }
                account.token
            }.get<List<PendingMcpAction>>("/api/v1/mcp/pending-actions")
            if(session.value?.userId==account.userId && app.preferences.url().trimEnd('/')==endpoint) pendingMcpActions.value=result
        } catch(e: NetworkFailure) {
            if(e.status==401) reauthenticationRequired.value=true
            if(e.status==404) pendingMcpActions.value=emptyList()
        } catch(_: java.io.IOException) { }
    }
    private fun resolveMcpAction(request: PendingMcpAction,decision: String) {
        val account=session.value ?: return
        val target=repository.value ?: return
        val endpoint=app.preferences.url().trimEnd('/')
        action {
            try {
                Api(endpoint) {
                    check(session.value?.userId==account.userId && app.preferences.tokenFor(account.userId,endpoint)==account.token) { "Аккаунт или сервер изменился" }
                    account.token
                }.request("/api/v1/mcp/pending-actions/${request.id}/$decision","POST")
                if(session.value?.userId==account.userId && app.preferences.url().trimEnd('/')==endpoint) target.synchronize()
            } catch(e: Exception) {
                refreshPendingMcpActions()
                throw e
            }
            refreshPendingMcpActions()
            message.value=when {
                decision=="reject" -> "Запрос AI-клиента отклонён"
                request.action=="DELETE" -> "Удаление выполнено после подтверждения"
                else -> "Изменение применено после подтверждения"
            }
        }
    }
    fun approveMcpAction(request: PendingMcpAction)=resolveMcpAction(request,"approve")
    fun rejectMcpAction(request: PendingMcpAction)=resolveMcpAction(request,"reject")
    fun save(content: Content,id: String=UUID.randomUUID().toString(),after: ()->Unit = {}) {
        action {
        val target=repository.value ?: app.repository()?.also { repository.value=it }
            ?: error("Сначала войди в аккаунт, чтобы сохранить запись")
        target.save(content,id)
        withContext(Dispatchers.Main) { after() }
        }
    }
    fun delete(item: Item) { action {
        val target=repository.value ?: app.repository()?.also { repository.value=it }
            ?: error("Сначала войди в аккаунт, чтобы удалить запись")
        target.save(item.content,item.id,true)
    } }
    fun complete(item: Item,completed: Boolean) { (item.content as? TaskContent)?.let { save(it.copy(completed=completed),item.id) } }
    fun mark(item: Item,date: LocalDate,completed: Boolean) { save(HabitMarkContent(item.id,date.toString(),completed),markId(item.id,date)) }
    fun resolve(conflict: Conflict,keepLocal: Boolean) { val target=repository.value ?: return; action { target.resolve(conflict,keepLocal) } }
    fun retryRejected(itemId: String) { val target=repository.value ?: return; action { target.retryRejected(itemId); message.value="Повтор отправки поставлен в очередь" } }
    fun resolveRejected(itemId: String) { val target=repository.value ?: return; action { target.moveRejectedToConflict(itemId) } }
    fun discardRejected(itemId: String) { val target=repository.value ?: return; action { target.discardRejected(itemId); message.value="Отклонённые изменения отменены" } }
    fun attach(noteId: String,uri: Uri) { val target=repository.value ?: return; action { target.attach(noteId,uri) } }
    fun applyPlan(item: Item,after: ()->Unit) {
        val target=repository.value ?: return
        action {
        busy.value=true
        try {target.applyPlan(item);message.value="План применён";withContext(Dispatchers.Main){after()}} finally {busy.value=false}
        }
    }
    fun saveReminderSettings(value: ReminderSettings,after: ()->Unit)=action {
        Reminders.saveSettings(app,value);reminderSettings.value=value;repository.value?.let {Reminders.reschedule(app,it)}
        withContext(Dispatchers.Main){after()}
    }
    fun exportBackup(uri: Uri) { val target=repository.value ?: return; action {busy.value=true;try{Backups.export(target,uri);message.value="Резервная копия сохранена"}finally{busy.value=false}} }
    fun inspectBackup(uri: Uri)=action {busy.value=true;try{backupPreview.value?.archive?.delete();backupPreview.value=null;backupPreview.value=Backups.inspect(app,uri)}finally{busy.value=false}}
    fun cancelBackup(){backupPreview.value?.archive?.delete();backupPreview.value=null}
    fun restoreBackup() { val target=repository.value ?: return; val preview=backupPreview.value ?: return; action {busy.value=true;try{val count=Backups.restore(target,preview);cancelBackup();message.value="Восстановлено записей: $count"}finally{busy.value=false}} }
    fun acceptShare(draft: SharedDraft,asTask: Boolean,after: ()->Unit = {},requireMatchingOwner: Boolean = false) {
        action {
        busy.value=true
        try {
            // A deep link can arrive while a signed-in ViewModel is still restoring its
            // repository. Don't silently discard the one-shot auto-save in that window.
            val repo=repository.value ?: app.repository()?.also { repository.value=it }
                ?: error("Сначала войди в аккаунт, чтобы сохранить запись")
            val targetSession=session.value ?: error("Сначала войди в аккаунт, чтобы сохранить запись")
            val targetUrl=app.preferences.url().trimEnd('/')
            if(requireMatchingOwner && (draft.ownerUserId!=targetSession.userId || draft.ownerServerUrl?.trimEnd('/')!=targetUrl)) {
                error("Черновик принадлежит другому аккаунту. Переключи аккаунт и открой ссылку снова.")
            }
            if(repo.dao.item(draft.id)==null) {
                val content = when {
                    draft.task != null -> draft.task.copy(title=draft.title.trim(),description=draft.text)
                    draft.habit != null -> draft.habit.copy(title=draft.title.trim(),description=draft.text)
                    asTask -> TaskContent(draft.title.trim(),description=draft.text,zoneId=ZoneId.systemDefault().id)
                    draft.note != null -> draft.note.copy(title=draft.title.trim(),text=draft.text)
                    else -> NoteContent(draft.title.trim(),draft.text)
                }
                repo.save(content,draft.id)
            }
            // Keep attachment retries independent from note creation: a failed copy must not
            // leave a record that causes the next attempt to skip the remaining files.
            val existing=repo.dao.item(draft.id)
            if(draft.files.isNotEmpty()) {
                val item=existing?.let { WireJson.decodeFromString<Item>(it.localJson) }
                require(item!=null && !item.deleted && item.content is NoteContent) { "Заметку с вложениями не удалось найти. Черновик сохранён для повтора." }
            }
            draft.files.forEachIndexed {index,file->val id=UUID.nameUUIDFromBytes("share:${draft.id}:$index".toByteArray()).toString();repo.attach(draft.id,Uri.fromFile(java.io.File(file.path)),file.name,file.mime,id)}
            app.shareInbox.remove(draft.id)
            failedAutoSaveDraftIds.value=failedAutoSaveDraftIds.value-draft.id
            message.value=when { draft.task!=null || asTask -> "Задача добавлена"; draft.habit!=null -> "Привычка добавлена"; else -> "Заметка добавлена" }
            withContext(Dispatchers.Main) { after() }
        } catch(e: CancellationException) {
            throw e
        } catch(e: Exception) {
            if(requireMatchingOwner) failedAutoSaveDraftIds.value=failedAutoSaveDraftIds.value+draft.id
            throw e
        } finally {busy.value=false}
        }
    }
    fun open(file: LocalFile,onFile: (java.io.File)->Unit) { val target=repository.value ?: return; action {
        val local=target.cachedFile(file)
        withContext(Dispatchers.Main) { onFile(local) }
    } }
    fun logout() = action {
        cancelSocialLogin()
        backupPreview.value?.archive?.delete(); backupPreview.value=null
        val token=session.value?.token
        if(token!=null) runCatching { Api(app.preferences.url()) { token }.request("/api/v1/logout","POST") }
        app.preferences.clear(); Reminders.clear(app); WorkManager.getInstance(app).cancelUniqueWork("account-sync")
        session.value=null; repository.value=null; reauthenticationRequired.value=false
        pendingMcpActions.value=emptyList()
        TrackerWidget.updateAll(app)
    }
    fun changePassword(currentPassword: String,newPassword: String,after: ()->Unit) = action {
        busy.value=true
        try {
            val account=requireNotNull(session.value) { "Сначала войди в аккаунт" }
            Api(app.preferences.url()) { account.token }.request(
                "/api/v1/account/password", "POST",
                WireJson.encodeToString(PasswordChangeRequest(currentPassword,newPassword)).toByteArray()
            )
            message.value="Пароль изменён. Другие сеансы и подключение ChatGPT завершены."
            withContext(Dispatchers.Main) { after() }
        } finally { busy.value=false }
    }
    fun deleteAccount() = action {
        val account=requireNotNull(session.value) { "Сначала войди в аккаунт" }
        busy.value=true
        try {
            Api(app.preferences.url()) { account.token }.request(
                "/api/v1/account/delete", "POST",
                WireJson.encodeToString(AccountDeletionRequest("DELETE")).toByteArray()
            )
            cancelSocialLogin()
            backupPreview.value?.archive?.delete(); backupPreview.value=null
            WorkManager.getInstance(app).cancelAllWork()
            val localData=app.detachLocalAccountData()
            withContext(Dispatchers.Main) {
                session.value=null
                repository.value=null
                kotlinx.coroutines.yield()
            }
            delay(120)
            app.eraseLocalAccountData(localData)
            Reminders.clear(app)
            TrackerWidget.updateAll(app)
            message.value="Аккаунт и облачные данные удалены"
        } finally { busy.value=false }
    }
}

@kotlinx.serialization.Serializable
private data class AccountDeletionRequest(val confirmation: String)
