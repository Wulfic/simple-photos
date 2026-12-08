/**
 * People / Pets merge UI (TODO.md §1 O2): the confirm dialog, the snackbar
 * with Undo, and the "Same person?" review screen. State lives in
 * [ClusterMergeController]; decisions in ClusterMerge.kt.
 */
package com.simplephotos.ui.screens.library

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simplephotos.data.remote.dto.ClusterMergeResult
import com.simplephotos.data.remote.dto.ClusterMergeUndoResult
import com.simplephotos.data.remote.dto.FaceCluster
import com.simplephotos.data.remote.dto.PetCluster
import com.simplephotos.data.repository.AiRepository
import com.simplephotos.data.repository.DiagnosticRepository
import com.simplephotos.data.repository.PhotoRepository
import com.simplephotos.ui.navigation.DetailNavBar
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_DIAGNOSTIC_LOGGING
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ClusterMerge"

/** Logcat + client_logs for a failed merge / undo / suggestion call. */
internal suspend fun reportClusterFailure(
    diagnosticRepository: DiagnosticRepository,
    dataStore: DataStore<Preferences>,
    event: String,
    fields: Map<String, String>,
) {
    Log.e(TAG, "$event: $fields")
    withContext(NonCancellable) {
        val enabled = dataStore.data.first()[KEY_DIAGNOSTIC_LOGGING] ?: false
        val diag = diagnosticRepository.createLogger(enabled)
        diag.warn("ClusterMerge", event, fields)
        diag.flush()
    }
}

/** Calls [onResume] on every resume EXCEPT the first (the ViewModel's own
 *  init load covers that) — e.g. returning from the review screen. The
 *  observer form, not `LifecycleResumeEffect` (N12: crashes on this BOM). */
@Composable
internal fun LifecycleResumeReload(onResume: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latest by rememberUpdatedState(onResume)
    DisposableEffect(owner) {
        var first = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (first) first = false else latest()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

/** Shows [ClusterMergeController.message] as a snackbar; "Undo" after a merge. */
@Composable
internal fun MergeMessages(ctl: ClusterMergeController, host: SnackbarHostState, onUndo: (String) -> Unit) {
    val m = ctl.message
    LaunchedEffect(m) {
        if (m == null) return@LaunchedEffect
        val result = host.showSnackbar(
            m.text,
            actionLabel = if (m.undoMergeId != null) "Undo" else null,
            duration = if (m.undoMergeId != null) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        ctl.consumeMessage()
        if (result == SnackbarResult.ActionPerformed && m.undoMergeId != null) onUndo(m.undoMergeId)
    }
}

/** The confirm dialog: how many, which name (a picker on a clash), and that it
 *  can be undone. Shown while [ClusterMergeController.plan] is set. */
@Composable
internal fun ClusterMergeDialog(ctl: ClusterMergeController, noun: MergeNoun, onConfirm: () -> Unit) {
    val plan = ctl.plan ?: return
    AlertDialog(
        onDismissRequest = { ctl.cancel() },
        title = { Text(mergeTitle(plan, noun)) },
        text = {
            Column {
                if (plan.needsNamePick) {
                    Text("Keep which name?", style = MaterialTheme.typography.titleSmall)
                    plan.names.forEach { name ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(selected = ctl.picked == name, onClick = { ctl.picked = name }),
                        ) {
                            RadioButton(selected = ctl.picked == name, onClick = { ctl.picked = name })
                            Text(name)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Text(mergeBody(plan, noun, ctl.picked))
                ctl.error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text("Couldn't merge: $it", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !ctl.busy) {
                if (ctl.busy) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Merging…")
                } else {
                    Text("Merge")
                }
            }
        },
        dismissButton = { TextButton(onClick = { ctl.cancel() }, enabled = !ctl.busy) { Text("Cancel") } },
    )
}

// ── "Same person?" / "Same pet?" review ──────────────────────────────────────

/** One side of a suggestion as the review screen draws it (person or pet). */
data class SuggestionCard(
    val id: Long,
    val label: String?,
    val species: String?,
    val photoCount: Int,
    val representative: String?,
    val repBboxX: Double?,
    val repBboxY: Double?,
    val repBboxW: Double?,
    val repBboxH: Double?,
) {
    fun candidate() = MergeCandidate(id, label, photoCount)
}

private fun FaceCluster.card() =
    SuggestionCard(id, label, null, photoCount, representative, repBboxX, repBboxY, repBboxW, repBboxH)

private fun PetCluster.card() =
    SuggestionCard(id, label, species, photoCount, representative, repBboxX, repBboxY, repBboxW, repBboxH)

/** A suggestion as the review queue sees it. */
data class SuggestionItem(val target: SuggestionCard, val other: SuggestionCard) : SuggestionPair {
    override val targetId: Long get() = target.id
    override val otherId: Long get() = other.id
}

/** The review queue for one [kind]; subclasses only supply the endpoints. */
abstract class ClusterSuggestionsViewModel(
    val kind: ReviewKind,
    noun: MergeNoun,
    private val list: suspend () -> List<SuggestionItem>,
    private val dismiss: suspend (Long, Long) -> Unit,
    mergeCall: suspend (List<Long>, String?) -> ClusterMergeResult,
    undoCall: suspend (String) -> ClusterMergeUndoResult,
    private val photoRepo: PhotoRepository,
    private val diagnosticRepository: DiagnosticRepository,
    private val dataStore: DataStore<Preferences>,
) : ViewModel() {
    private val tag = if (kind == ReviewKind.FACE) "face" else "pet"
    var loading by mutableStateOf(true); private set
    var working by mutableStateOf(false); private set
    var queue by mutableStateOf(ReviewQueue<SuggestionItem>(emptyList())); private set
    var serverBaseUrl by mutableStateOf(""); private set

    val merge = ClusterMergeController(
        noun,
        merge = { ids, label -> withContext(Dispatchers.IO) { mergeCall(ids, label) } },
        undoMerge = { id -> withContext(Dispatchers.IO) { undoCall(id) } },
        report = { event, fields -> reportClusterFailure(diagnosticRepository, dataStore, "$tag $event", fields) },
    )

    init { load() }

    fun load() {
        viewModelScope.launch {
            loading = true
            try {
                serverBaseUrl = withContext(Dispatchers.IO) { photoRepo.getServerBaseUrl() }
                queue = ReviewQueue(withContext(Dispatchers.IO) { list() })
            } catch (e: Exception) {
                reportClusterFailure(diagnosticRepository, dataStore, "$tag suggestions load failed", mapOf("error" to (e.message ?: "")))
                queue = ReviewQueue(emptyList())
            }
            loading = false
        }
    }

    fun same() {
        val p = queue.current ?: return
        viewModelScope.launch {
            working = true
            merge.mergeNow(listOf(p.target.candidate(), p.other.candidate()))?.let { gone ->
                queue = queue.withoutClusters(gone)
            }
            working = false
        }
    }

    /** The dialog path (a name clash) confirms here. */
    fun confirmMerge() {
        viewModelScope.launch {
            merge.confirm()?.let { gone -> queue = queue.withoutClusters(gone) }
        }
    }

    fun different() {
        val p = queue.current ?: return
        viewModelScope.launch {
            working = true
            try {
                withContext(Dispatchers.IO) { dismiss(p.targetId, p.otherId) }
                queue = queue.dismissed(p)
            } catch (e: Exception) {
                reportClusterFailure(
                    diagnosticRepository, dataStore, "$tag suggestion dismiss failed",
                    mapOf("a" to p.targetId.toString(), "b" to p.otherId.toString(), "error" to (e.message ?: "")),
                )
            }
            working = false
        }
    }

    fun skip() { queue = queue.skip() }

    /** After an undo the merged-away clusters exist again: ask the server afresh. */
    fun undoMerge(mergeId: String) {
        viewModelScope.launch { if (merge.undo(mergeId)) load() }
    }
}

@HiltViewModel
class PeopleSuggestionsViewModel @Inject constructor(
    repo: AiRepository,
    photoRepo: PhotoRepository,
    diagnosticRepository: DiagnosticRepository,
    dataStore: DataStore<Preferences>,
) : ClusterSuggestionsViewModel(
    ReviewKind.FACE,
    PEOPLE_NOUN,
    list = { repo.listFaceSuggestions().map { SuggestionItem(it.target.card(), it.other.card()) } },
    dismiss = repo::dismissFaceSuggestion,
    mergeCall = repo::mergeFaceClusters,
    undoCall = repo::undoFaceMerge,
    photoRepo, diagnosticRepository, dataStore,
)

@HiltViewModel
class PetSuggestionsViewModel @Inject constructor(
    repo: AiRepository,
    photoRepo: PhotoRepository,
    diagnosticRepository: DiagnosticRepository,
    dataStore: DataStore<Preferences>,
) : ClusterSuggestionsViewModel(
    ReviewKind.PET,
    PETS_NOUN,
    list = { repo.listPetSuggestions().map { SuggestionItem(it.target.card(), it.other.card()) } },
    dismiss = repo::dismissPetSuggestion,
    mergeCall = repo::mergePetClusters,
    undoCall = repo::undoPetMerge,
    photoRepo, diagnosticRepository, dataStore,
)

@Composable
fun PeopleSuggestionsScreen(onBack: () -> Unit, vm: PeopleSuggestionsViewModel = hiltViewModel()) =
    ClusterSuggestionsScreen(onBack, vm, PEOPLE_NOUN)

@Composable
fun PetSuggestionsScreen(onBack: () -> Unit, vm: PetSuggestionsViewModel = hiltViewModel()) =
    ClusterSuggestionsScreen(onBack, vm, PETS_NOUN)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClusterSuggestionsScreen(
    onBack: () -> Unit,
    vm: ClusterSuggestionsViewModel,
    noun: MergeNoun,
) {
    val kind = vm.kind
    val snackbar = remember { SnackbarHostState() }
    MergeMessages(vm.merge, snackbar, onUndo = vm::undoMerge)
    ClusterMergeDialog(vm.merge, noun, onConfirm = vm::confirmMerge)
    val pair = vm.queue.current
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                DetailNavBar()
                TopAppBar(
                    title = {
                        Text(if (!vm.loading && pair != null) "${kind.title} · ${vm.queue.remaining} left" else kind.title)
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    windowInsets = WindowInsets(0),
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                vm.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                pair == null -> Column(
                    Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No more suggestions.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = vm::load) { Text("Check again") }
                        Button(onClick = onBack) { Text("Back to ${kind.listName}") }
                    }
                }
                else -> Column(
                    Modifier.fillMaxSize().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        kind.question,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        listOf(pair.target, pair.other).forEach { c ->
                            Box(Modifier.weight(1f)) {
                                ClusterTile(
                                    label = kind.cardName(c.label, c.species),
                                    subtitle = "${c.photoCount} photo${if (c.photoCount == 1) "" else "s"}" +
                                        if (c.photoCount < 2) " · not shown in ${kind.listName}" else "",
                                    thumbUrl = c.representative?.let { id ->
                                        if (vm.serverBaseUrl.isNotEmpty()) "${vm.serverBaseUrl}/api/photos/$id/thumb" else null
                                    },
                                    faceBox = tileFaceBoxOf(c.repBboxX, c.repBboxY, c.repBboxW, c.repBboxH),
                                    onClick = {},
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    val busy = vm.working || vm.merge.busy
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = vm::same, enabled = !busy) { Text(kind.sameLabel) }
                        OutlinedButton(onClick = vm::different, enabled = !busy) { Text("Not the same") }
                        TextButton(onClick = vm::skip, enabled = !busy) { Text("Skip") }
                    }
                }
            }
        }
    }
}
