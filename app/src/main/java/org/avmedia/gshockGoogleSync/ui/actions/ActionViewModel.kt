package org.avmedia.gshockGoogleSync.ui.actions

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import org.avmedia.gshockGoogleSync.ActionContainer
import javax.inject.Inject

/**
 * Thin, screen-scoped facade over [org.avmedia.gshockGoogleSync.ActionContainer] for Compose screens.
 *
 * All action state and dispatch logic live in [org.avmedia.gshockGoogleSync.ActionContainer].
 * Edits on the Actions screen take effect and persist to the scratchpad immediately via [ActionContainer.updateAction].
 */
@HiltViewModel
class ActionsViewModel @Inject constructor(
    private val container: ActionContainer,
) : ViewModel() {

    val actions: StateFlow<List<ActionContainer.Action>> = container.actions

    fun <T : ActionContainer.Action> getAction(type: Class<T>): T = container.getAction(type)

    fun <T : ActionContainer.Action> isEnabled(type: Class<T>): Boolean =
        container.getAction(type).enabled

    fun <T : ActionContainer.Action> setEnabled(type: Class<T>, enabled: Boolean) {
        val action = container.getAction(type)
        if (action.enabled != enabled) {
            action.enabled = enabled
            container.updateAction(action)
        }
    }

    fun cameraOrientation(): ActionContainer.CameraOrientation =
        container.getAction(ActionContainer.PhotoAction::class.java).cameraOrientation

    fun setCameraOrientation(orientation: ActionContainer.CameraOrientation) {
        val action = container.getAction(ActionContainer.PhotoAction::class.java)
        if (action.cameraOrientation != orientation) {
            action.cameraOrientation = orientation
            container.updateAction(action)
        }
    }

    fun phoneNumber(): String =
        container.getAction(ActionContainer.PhoneDialAction::class.java).phoneNumber

    fun setPhoneNumber(number: String) {
        val action = container.getAction(ActionContainer.PhoneDialAction::class.java)
        if (action.phoneNumber != number) {
            action.phoneNumber = number
            container.updateAction(action)
        }
    }

    override fun onCleared() = container.onCleared()
}
