/*
 * Copyright 2022 Jason Monk
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.konstructor.frontend.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.Space
import com.monkopedia.konstructor.frontend.ui.dialogs.pickFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DialogState(
    val showCreateWorkspace: Boolean = false,
    val showEditWorkspace: Space? = null,
    val showCreateKonstruction: String? = null, // workspaceId
    val showEditKonstruction: Konstruction? = null,
    val showConnectionLost: Boolean = false,
    val showSyncConflict: Boolean = false
)

class NavigationDialogViewModel(
    private val serviceHolder: ServiceHolder,
    private val mutations: WorkspaceMutations
) : ViewModel() {

    private val _dialogState = MutableStateFlow(DialogState())
    val dialogState: StateFlow<DialogState> = _dialogState.asStateFlow()

    /** Callback invoked after any mutation so UI can refresh lists. */
    var onMutation: (() -> Unit)? = null

    init {
        viewModelScope.launch {
            serviceHolder.connected.collect { connected ->
                if (!connected && serviceHolder.service.value == null) {
                    _dialogState.value = _dialogState.value.copy(showConnectionLost = true)
                } else {
                    _dialogState.value = _dialogState.value.copy(showConnectionLost = false)
                }
            }
        }
    }

    fun showCreateWorkspaceDialog() {
        _dialogState.value = _dialogState.value.copy(showCreateWorkspace = true)
    }

    fun hideCreateWorkspaceDialog() {
        _dialogState.value = _dialogState.value.copy(showCreateWorkspace = false)
    }

    fun showEditWorkspaceDialog(space: Space) {
        _dialogState.value = _dialogState.value.copy(showEditWorkspace = space)
    }

    fun hideEditWorkspaceDialog() {
        _dialogState.value = _dialogState.value.copy(showEditWorkspace = null)
    }

    fun showCreateKonstructionDialog(workspaceId: String) {
        _dialogState.value = _dialogState.value.copy(showCreateKonstruction = workspaceId)
    }

    fun hideCreateKonstructionDialog() {
        _dialogState.value = _dialogState.value.copy(showCreateKonstruction = null)
    }

    fun showEditKonstructionDialog(konstruction: Konstruction) {
        _dialogState.value = _dialogState.value.copy(showEditKonstruction = konstruction)
    }

    fun hideEditKonstructionDialog() {
        _dialogState.value = _dialogState.value.copy(showEditKonstruction = null)
    }

    fun showSyncConflictDialog() {
        _dialogState.value = _dialogState.value.copy(showSyncConflict = true)
    }

    fun hideSyncConflictDialog() {
        _dialogState.value = _dialogState.value.copy(showSyncConflict = false)
    }

    fun createWorkspace(name: String) = mutate(::hideCreateWorkspaceDialog) {
        mutations.createWorkspace(name)
    }

    fun deleteWorkspace(space: Space) = mutate(::hideEditWorkspaceDialog) {
        mutations.deleteWorkspace(space)
    }

    fun renameWorkspace(id: String, name: String) = mutate(::hideEditWorkspaceDialog) {
        mutations.renameWorkspace(id, name)
    }

    fun createKonstruction(name: String, workspaceId: String) =
        mutate(::hideCreateKonstructionDialog) {
            mutations.createKonstruction(workspaceId, name)
        }

    fun deleteKonstruction(konstruction: Konstruction) = mutate(::hideEditKonstructionDialog) {
        mutations.deleteKonstruction(konstruction)
    }

    fun renameKonstruction(workspaceId: String, id: String, name: String) =
        mutate(::hideEditKonstructionDialog) {
            mutations.renameKonstruction(workspaceId, id, name)
        }

    /**
     * Opens the `.stl` file picker and uploads the chosen file as a new STL konstruction in
     * [workspaceId]. Shared by the navigation pane's upload row and the e2e bridge so the test
     * drives the same path the UI does.
     */
    fun pickAndUploadStl(workspaceId: String) = pickFile(accept = ".stl") { fileName, bytes ->
        mutate { mutations.uploadStl(workspaceId, fileName.removeSuffix(".stl"), bytes) }
    }

    /**
     * Runs a mutation, notifies [onMutation] on success, and finally hides the
     * originating dialog. Failures are swallowed (matching the dialog UX) so a
     * transient RPC error can't leave the dialog stuck open.
     */
    private fun mutate(hideDialog: () -> Unit = {}, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
                onMutation?.invoke()
            } catch (_: Exception) {
            }
            hideDialog()
        }
    }
}
