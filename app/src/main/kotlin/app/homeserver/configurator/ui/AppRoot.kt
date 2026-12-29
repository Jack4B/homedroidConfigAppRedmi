package app.homeserver.configurator.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.R
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.ui.screens.AccountScreen
import app.homeserver.configurator.ui.screens.AccountsScreen
import app.homeserver.configurator.ui.screens.AccountsViewModel
import app.homeserver.configurator.ui.screens.BatteryScreen
import app.homeserver.configurator.ui.screens.BatteryViewModel
import app.homeserver.configurator.ui.screens.DashboardScreen
import app.homeserver.configurator.ui.screens.DevicesScreen
import app.homeserver.configurator.ui.screens.DevicesViewModel
import app.homeserver.configurator.ui.screens.HomeViewModel
import app.homeserver.configurator.ui.screens.OnboardingScreen
import app.homeserver.configurator.ui.screens.OnboardingViewModel
import app.homeserver.configurator.ui.screens.SettingsScreen
import app.homeserver.configurator.ui.screens.SettingsViewModel
import app.homeserver.configurator.ui.screens.SetupScreen
import app.homeserver.configurator.ui.screens.SetupViewModel
import app.homeserver.configurator.ui.screens.WizardScreen
import app.homeserver.configurator.ui.screens.XiaomiLoginScreen

object Routes {
    const val WIZARD = "wizard"
    const val DASHBOARD = "dashboard"
    const val DEVICES = "devices"
    const val ACCOUNTS = "accounts"
    const val ACCOUNT = "account/{key}"
    const val XIAOMI = "xiaomi-login"
    const val ONBOARDING = "onboarding"
    const val BATTERY = "battery"
    const val SETUP = "setup"
    const val SETTINGS = "settings"
}

@Composable
inline fun <reified VM : ViewModel> containerViewModel(container: AppContainer, crossinline create: (AppContainer) -> VM): VM =
    viewModel(factory = viewModelFactory { initializer { create(container) } })

@Composable
fun AppRoot(container: AppContainer, start: String? = null) {
    val nav = rememberNavController()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val first = remember { start ?: if (settings.wizardDone) Routes.DASHBOARD else Routes.WIZARD }
    val route = nav.currentBackStackEntryAsState().value?.destination?.route

    fun tab(target: String) = nav.navigate(target) {
        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }

    /** Kreator znika ze stosu, żeby „wstecz” nie wracało do zamkniętego kroku. */
    fun leaveWizard(target: String) {
        container.settings.update { it.copy(wizardDone = true) }
        nav.navigate(Routes.DASHBOARD) { popUpTo(nav.graph.id) { inclusive = true } }
        if (target != Routes.DASHBOARD) nav.navigate(target)
    }

    Scaffold(
        bottomBar = {
            if (route != Routes.WIZARD && route != Routes.XIAOMI) {
                NavigationBar {
                    @Composable
                    fun item(target: String, label: String, icon: Painter) = NavigationBarItem(
                        selected = route == target || (target == Routes.ACCOUNTS && route == Routes.ACCOUNT),
                        onClick = { tab(target) },
                        icon = { Icon(icon, null) },
                        label = { Text(label, maxLines = 1) },
                    )
                    item(Routes.DASHBOARD, "Start", rememberVectorPainter(Icons.Default.Home))
                    item(Routes.DEVICES, "Skaner", rememberVectorPainter(Icons.Default.Search))
                    item(Routes.ACCOUNTS, "Konta", rememberVectorPainter(Icons.Default.AccountCircle))
                    item(Routes.ONBOARDING, "Do HA", rememberVectorPainter(Icons.AutoMirrored.Filled.List))
                    item(Routes.BATTERY, "Bateria", painterResource(R.drawable.ic_battery))
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding)) {
            if (settings.dryRun) DryRunBanner()
            NavHost(nav, first) {
                composable(Routes.WIZARD) {
                    WizardScreen(containerViewModel(container) { HomeViewModel(it) }, ::leaveWizard)
                }
                composable(Routes.DASHBOARD) {
                    DashboardScreen(
                        containerViewModel(container) { HomeViewModel(it) },
                        openWizard = { nav.navigate(Routes.WIZARD) },
                        openBattery = { tab(Routes.BATTERY) },
                        openSetup = { nav.navigate(Routes.SETUP) },
                        openSettings = { nav.navigate(Routes.SETTINGS) },
                    )
                }
                composable(Routes.DEVICES) { DevicesScreen(containerViewModel(container) { DevicesViewModel(it) }) }
                composable(Routes.ACCOUNTS) {
                    AccountsScreen(containerViewModel(container) { AccountsViewModel(it) }) { nav.navigate("account/${it.key}") }
                }
                composable(Routes.ACCOUNT) { entry ->
                    val account = Account.entries.first { it.key == entry.arguments?.getString("key") }
                    AccountScreen(
                        account,
                        containerViewModel(container) { AccountsViewModel(it) },
                        back = { nav.popBackStack() },
                        xiaomiLogin = { nav.navigate(Routes.XIAOMI) },
                    )
                }
                composable(Routes.XIAOMI) {
                    XiaomiLoginScreen(containerViewModel(container) { AccountsViewModel(it) }) { nav.popBackStack() }
                }
                composable(Routes.ONBOARDING) { OnboardingScreen(containerViewModel(container) { OnboardingViewModel(it) }) { nav.navigate(Routes.SETUP) } }
                composable(Routes.SETUP) { SetupScreen(containerViewModel(container) { SetupViewModel(it) }) { nav.popBackStack() } }
                composable(Routes.SETTINGS) { SettingsScreen(containerViewModel(container) { SettingsViewModel(it) }) { nav.popBackStack() } }
                composable(Routes.BATTERY) { BatteryScreen(containerViewModel(container) { BatteryViewModel(it) }) }
            }
        }
    }
}
