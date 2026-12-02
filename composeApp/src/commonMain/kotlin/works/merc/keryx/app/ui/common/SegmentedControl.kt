package works.merc.keryx.app.ui.common

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.DrawableResource

/**
 * A single-select control. `expect`/`actual` per platform: the desktop `actual` renders a
 * native-looking bordered, filled-background segmented row rather than a horizontally-scrolling
 * row of pill chips — segments size to their label content (`Modifier.weight(1f)` is deliberately
 * not used) so labels never wrap/truncate. The Android `actual` delegates to M3's own
 * `SingleChoiceSegmentedButtonRow` + `SegmentedButton` to match Android's native visual language.
 *
 * @param label What the control chooses, when that is shown beside it rather than on it: each
 *   segment's accessible name becomes "[label], option" ([segmentAccessibleName]), so a screen reader
 *   says what "Never" refers to. `null` (the default) leaves each segment named by its own text.
 */
@Composable
expect fun <T> SegmentedControl(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, label: String? = null)

/** The accessible name of a [SegmentedControl] segment: [optionLabel] alone, or "[label], [optionLabel]". */
internal fun segmentAccessibleName(label: String?, optionLabel: String): String =
    if (label == null) optionLabel else "$label, $optionLabel"

/**
 * A pop-up button rendered with the same visual language as [SegmentedControl]'s selected segment
 * on desktop: [icon] leads, [label] names the current choice, a trailing chevron says it opens a menu, and
 * [onClick] opens it (typically `NativeMenuAnchor`'s `open`). [highlighted] fills it as a checked
 * chip, for a choice that narrows what is shown — `ArticleListPane`'s list mode (`HomeViewModel.mode`)
 * whenever it is not "All". `expect`/`actual` per platform: the Android `actual` is M3's own
 * `FilterChip` with a dropdown arrow, M3's chip-with-menu idiom.
 *
 * @param icon What the menu is about, before [label] — `ArticleListPane` passes the filter icon,
 *   since its menu holds both the list mode and the sort order.
 * @param label The current choice, shown on the chip.
 * @param accessibilityLabel What the chip chooses, announced with [label] as its state.
 */
@Composable
expect fun MenuChip(icon: DrawableResource, label: String, accessibilityLabel: String, highlighted: Boolean, onClick: () -> Unit)
