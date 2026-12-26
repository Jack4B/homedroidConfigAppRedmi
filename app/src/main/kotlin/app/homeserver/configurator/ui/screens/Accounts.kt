package app.homeserver.configurator.ui.screens

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.integrations.XiaomiCloudClient
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.ResultText
import app.homeserver.configurator.ui.SecretField
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.StatusRow
import kotlinx.coroutines.flow.MutableStateFlow

class AccountsViewModel(app: AppContainer) : BaseViewModel(app) {
    val profiles = app.db.profiles().observe().state(emptyList())
    val xiaomiDone = MutableStateFlow(false)

    fun configured(account: Account): Boolean = app.accounts.hasAny(account)

    fun values(account: Account): Map<String, String> = account.fields.associate { it.key to app.accounts.value(account, it.key) }

    fun save(account: Account, values: Map<String, String>) {
        app.accounts.save(account, values)
        show(ActionResult(true, "Zapisano w zaszyfrowanym magazynie"))
    }

    fun saveAndTest(account: Account, values: Map<String, String>) = action("Testuję połączenie…") {
        app.accounts.save(account, values)
        app.accounts.test(account)
    }

    fun clear(account: Account, onCleared: () -> Unit) = action("Usuwam dane…") {
        app.accounts.clear(account)
        onCleared()
        ActionResult(true, "Dane konta usunięte z telefonu")
    }

    fun finishXiaomi(userId: String, passToken: String) = action("Kończę logowanie Xiaomi…") {
        app.accounts.xiaomiLogin(userId, passToken).also { xiaomiDone.value = true }
    }
}

@Composable
fun AccountsScreen(vm: AccountsViewModel, open: (Account) -> Unit) {
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    Page("Konta i logowanie") {
        item { Note("Hasła i tokeny są szyfrowane kluczem z Android Keystore i nie opuszczają telefonu, poza logowaniem do Twoich usług.") }
        items(Account.entries) { account ->
            val profile = profiles.firstOrNull { it.account == account.key }
            Section(account.label) {
                StatusRow(
                    if (vm.configured(account)) "Skonfigurowane" else "Nieskonfigurowane",
                    profile?.lastTestOk,
                    profile?.lastTestMessage?.lineSequence()?.firstOrNull() ?: "jeszcze nie testowano",
                    action = { OutlinedButton(onClick = { open(account) }) { Text("Otwórz") } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountScreen(account: Account, vm: AccountsViewModel, back: () -> Unit, xiaomiLogin: () -> Unit) {
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val values = remember(account) { mutableStateMapOf<String, String>().apply { putAll(vm.values(account)) } }
    Column(Modifier.imePadding()) {
        Page(account.label) {
            item { TextButton(onClick = back) { Text("Wróć do listy kont") } }
            item { Text(account.help, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(account.fields) { field ->
                if (field.options.isEmpty()) {
                    SecretField(
                        values[field.key].orEmpty(), { values[field.key] = it }, field.label, field.secret,
                        hint = field.hint, number = field.key == "port",
                    )
                } else {
                    Column {
                        Text(field.label, style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            field.options.forEach { (value, label) ->
                                FilterChip(values[field.key] == value, { values[field.key] = value }, { Text(label) })
                            }
                        }
                    }
                }
            }
            if (account == Account.XIAOMI) {
                item {
                    Button(onClick = { vm.save(account, values); vm.dismissResult(); xiaomiLogin() }, enabled = busy == null, modifier = Modifier.fillMaxWidth()) {
                        Text("Zaloguj na stronie Xiaomi")
                    }
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.saveAndTest(account, values) }, enabled = busy == null) { Text("Testuj połączenie") }
                    OutlinedButton(onClick = { vm.save(account, values) }, enabled = busy == null) { Text("Zapisz") }
                    TextButton(
                        onClick = { vm.clear(account) { values.clear(); values.putAll(vm.values(account)) } },
                        enabled = busy == null,
                    ) { Text("Wyczyść konto") }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Note(it) }
                    ResultText(result)
                }
            }
        }
    }
}

/**
 * Oficjalna strona logowania Xiaomi. Aplikacja nie wstrzykuje skryptów i nie czyta formularza;
 * po zalogowaniu pobiera tylko ciasteczko sesji, a dane przeglądarki kasuje.
 */
@SuppressLint("SetJavaScriptEnabled") // strona logowania, 2FA i captcha nie działają bez JS
@Composable
fun XiaomiLoginScreen(vm: AccountsViewModel, back: () -> Unit) {
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val done by vm.xiaomiDone.collectAsStateWithLifecycle()
    var captured by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("account.xiaomi.com") }

    LaunchedEffect(done) { if (done) clearBrowser() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(host, Modifier.weight(1f).padding(8.dp), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = back) { Text(if (done) "Gotowe" else "Anuluj") }
        }
        if (captured) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(it) }
                ResultText(result)
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize().imePadding(),
                factory = { context ->
                    clearBrowser()
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val url = request.url
                                val allowed = url.scheme == "https" && XiaomiCloudClient.isXiaomiHost(url.host.orEmpty())
                                return request.isForMainFrame && !allowed
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                host = view.url?.let { it.toUri().host }.orEmpty()
                                val cookies = CookieManager.getInstance().getCookie("${XiaomiCloudClient.ACCOUNT_URL}/pass/").orEmpty()
                                    .split(';').associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
                                val user = cookies["userId"].orEmpty()
                                val token = cookies["passToken"].orEmpty()
                                if (!captured && user.isNotEmpty() && token.isNotEmpty()) {
                                    captured = true
                                    vm.finishXiaomi(user, token)
                                }
                            }
                        }
                        loadUrl(XiaomiCloudClient.LOGIN_PAGE)
                    }
                },
                onRelease = {
                    it.stopLoading()
                    it.clearHistory()
                    it.clearCache(true)
                    it.destroy()
                    clearBrowser()
                },
            )
        }
    }
}

private fun clearBrowser() {
    CookieManager.getInstance().removeAllCookies(null)
    CookieManager.getInstance().flush()
    WebStorage.getInstance().deleteAllData()
}
