package app.homeserver.configurator.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.shortMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

abstract class BaseViewModel(protected val app: AppContainer) : ViewModel() {
    /** Opis trwającej akcji; `null`, gdy ekran jest gotowy na następną. */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _result = MutableStateFlow<ActionResult?>(null)
    val result: StateFlow<ActionResult?> = _result.asStateFlow()

    val settings = app.settings.settings
    protected val dryRun: Boolean get() = settings.value.dryRun

    protected fun action(label: String, block: suspend (progress: (String) -> Unit) -> ActionResult?) {
        if (_busy.value != null) return
        _busy.value = label
        _result.value = null
        // Zakres aplikacji, nie ekranu: wyjście z zakładki nie może przerwać testu ładowania w połowie.
        app.scope.launch {
            try {
                _result.value = block { _busy.value = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _result.value = ActionResult(false, e.shortMessage(300))
            } finally {
                _busy.value = null
            }
        }
    }

    protected fun show(result: ActionResult?) {
        _result.value = result
    }

    fun dismissResult() = show(null)

    protected fun <T> Flow<T>.state(initial: T): StateFlow<T> =
        stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)
}
