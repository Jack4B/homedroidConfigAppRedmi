package app.homeserver.configurator.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.onboarding.addByAddress
import app.homeserver.configurator.ui.ActionStatus
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.SecretField
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.StatusRow

private const val MOSQUITTO = "mosquitto"
private const val TOKEN = "token"

class SetupViewModel(app: AppContainer) : BaseViewModel(app) {
    val setup = app.autoSetup.state

    fun value(account: Account, key: String) = app.accounts.value(account, key)
    val profileUrl: String get() = value(Account.HA, "url").trimEnd('/') + "/profile/security"

    fun openHomedroid() {
        app.homedroid.refreshInstalled()
        if (!app.homedroid.open()) show(ActionResult(false, "Nie udało się otworzyć Homedroida"), MOSQUITTO)
    }

    fun start(user: String, password: String, token: String) {
        dismissResult()
        app.accounts.save(Account.MQTT, mapOf("user" to user, "password" to password))
        app.accounts.save(Account.HA, mapOf("token" to token))
        app.autoSetup.start()
    }

    fun addByAddress(input: String) = action("Sprawdzam $input…", ADDRESS) { addByAddress(app, input) }

    fun cannotOpen() = show(ActionResult(false, "Nie znalazłem przeglądarki. Otwórz ręcznie $profileUrl"), TOKEN)
}

@Composable
fun SetupScreen(vm: SetupViewModel, back: () -> Unit) {
    val setup by vm.setup.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    var user by remember { mutableStateOf(vm.value(Account.MQTT, "user")) }
    var password by remember { mutableStateOf(vm.value(Account.MQTT, "password")) }
    var token by remember { mutableStateOf(vm.value(Account.HA, "token")) }
    val browser = LocalUriHandler.current
    val idle = !setup.running && busy == null

    Column(Modifier.imePadding()) {
        Page("Automatyczna konfiguracja", { TextButton(onClick = back) { Text("Wróć") } }) {
            item {
                Section("1. Login i hasło Mosquitto") {
                    Note("Homedroid → moduł Eclipse Mosquitto → Manage. Skopiuj je i wklej tutaj.")
                    OutlinedButton(onClick = vm::openHomedroid) { Text("Otwórz Homedroida") }
                    ActionStatus(vm, MOSQUITTO)
                    SecretField(user, { user = it }, "Użytkownik", secret = false)
                    SecretField(password, { password = it }, "Hasło", secret = true)
                }
            }
            item {
                Section("2. Token Home Assistanta") {
                    Note("Na dole strony naciśnij „Utwórz token”, skopiuj go i wklej tutaj. Konto musi być administratorem.")
                    OutlinedButton(
                        onClick = {
                            try {
                                browser.openUri(vm.profileUrl)
                            } catch (_: IllegalArgumentException) {
                                vm.cannotOpen()
                            }
                        },
                    ) { Text("Otwórz stronę z tokenami") }
                    ActionStatus(vm, TOKEN)
                    SecretField(token, { token = it }, "Token długoterminowy", secret = true)
                }
            }
            item {
                Section("3. Reszta sama") {
                    Note(
                        "Aplikacja przeskanuje sieć, przełączy gniazdka Tasmota na Mosquitto w tym telefonie (po zapisaniu ich kopii), " +
                            "włączy LAN Control w lampach Yeelight i doda integracje w Home Assistancie.",
                    )
                    Button(
                        onClick = { vm.start(user, password, token) },
                        enabled = idle && user.isNotBlank() && password.isNotEmpty() && token.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (setup.steps.isEmpty()) "Skonfiguruj wszystko" else "Uruchom ponownie") }
                    if (setup.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    setup.steps.forEach { StatusRow(it.title, it.ok, it.text) }
                    if (!setup.running && setup.steps.isNotEmpty()) {
                        Note("Popraw to, co ma ostrzeżenie, i uruchom ponownie. Gotowe gniazdka i integracje nie zostaną zmienione drugi raz.")
                    }
                }
            }
            item { AddByAddress(vm, idle, vm::addByAddress) }
        }
    }
}
