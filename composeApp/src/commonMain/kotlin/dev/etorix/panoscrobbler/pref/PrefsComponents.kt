package dev.etorix.panoscrobbler.pref

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.UserAccountSerializable
import dev.etorix.panoscrobbler.icons.ArrowDropDown
import dev.etorix.panoscrobbler.icons.Icons
import dev.etorix.panoscrobbler.icons.KeyboardArrowLeftAutoMirrored
import dev.etorix.panoscrobbler.icons.KeyboardArrowRightAutoMirrored
import dev.etorix.panoscrobbler.icons.Lock
import dev.etorix.panoscrobbler.icons.Logout
import dev.etorix.panoscrobbler.icons.ResetSettings
import dev.etorix.panoscrobbler.icons.ToggleOff
import dev.etorix.panoscrobbler.icons.ToggleOn
import dev.etorix.panoscrobbler.navigation.PanoRoute
import dev.etorix.panoscrobbler.onboarding.LoginDestinations
import dev.etorix.panoscrobbler.ui.AppIcon
import dev.etorix.panoscrobbler.ui.IconButtonWithTooltip
import dev.etorix.panoscrobbler.ui.PanoDropdownMenu
import dev.etorix.panoscrobbler.ui.myCheckableItemColors
import dev.etorix.panoscrobbler.ui.myTransparentCheckableItemColors
import dev.etorix.panoscrobbler.utils.LocaleUtils.format
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import pano_scrobbler.composeapp.generated.resources.Res
import pano_scrobbler.composeapp.generated.resources.move_left
import pano_scrobbler.composeapp.generated.resources.move_right
import pano_scrobbler.composeapp.generated.resources.no_apps_enabled
import pano_scrobbler.composeapp.generated.resources.nothing
import pano_scrobbler.composeapp.generated.resources.pref_logout
import pano_scrobbler.composeapp.generated.resources.reset
import pano_scrobbler.composeapp.generated.resources.scrobbler_off
import pano_scrobbler.composeapp.generated.resources.scrobbler_on
import kotlin.math.roundToInt

private val mainPrefs get() = PlatformStuff.mainPrefs

@Composable
fun SwitchPref(
    text: String,
    value: Boolean,
    copyToSave: MainPrefs.(Boolean) -> MainPrefs,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
) {
    ListItem(
        modifier = modifier,
        enabled = enabled,
        checked = value,
        colors = ListItemDefaults.myTransparentCheckableItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        onCheckedChange = { newValue ->
            Stuff.appScope.launch { mainPrefs.updateData { it.copyToSave(newValue) } }
        },
        supportingContent = if (summary != null) {
            {
                Text(summary)
            }
        } else null,
        trailingContent = {
            Switch(
                checked = value,
                onCheckedChange = null,
                enabled = enabled,
            )
        }
    ) {
        Text(text)
    }
}


@Composable
fun TextPref(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    locked: Boolean = false,
) {
    ListItem(
        modifier = modifier.alpha(if (!locked) 1f else 0.5f),
        enabled = enabled,
        onClick = onClick,
        colors = ListItemDefaults.myCheckableItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = if (locked) {
            {
                Icon(
                    imageVector = Icons.Lock,
                    contentDescription = null,
                )
            }
        } else null,
        supportingContent = if (summary != null) {
            {
                Text(summary)
            }
        } else null,
    ) {
        Text(text)
    }
}

@Composable
fun <T> DropdownPref(
    text: String,
    selectedValue: T?,
    values: Iterable<T>,
    toLabel: @Composable (T) -> String,
    copyToSave: MainPrefs.(T) -> MainPrefs,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }

    ListItem(
        modifier = modifier,
        enabled = enabled,
        checked = expanded,
        colors = ListItemDefaults.myCheckableItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        onCheckedChange = { expanded = it },
        supportingContent = if (selectedValue != null) {
            {
                Text(
                    text = toLabel(selectedValue),
                    color = if (isError) MaterialTheme.colorScheme.error else Color.Unspecified
                )
            }
        } else null,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text)

            Icon(
                imageVector = Icons.ArrowDropDown,
                contentDescription = null,
            )
            Box {
                if (expanded) {
                    PanoDropdownMenu(
                        expanded = true,
                        onDismissRequest = { expanded = false }
                    ) {
                        values.forEach { value ->
                            item(
                                text = { Text(text = toLabel(value)) },
                                onClick = {
                                    Stuff.appScope.launch {
                                        mainPrefs.updateData {
                                            it.copyToSave(
                                                value
                                            )
                                        }
                                    }
                                    expanded = false
                                },
                                enabled = selectedValue != value
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MultiSelectDropdownPref(
    text: String,
    checkedValues: Set<String>,
    values: Set<String>,
    toLabel: @Composable (String) -> String,
    canReorder: Boolean, // false = keep the ordering from "values"
    copyToSave: MainPrefs.(Set<String>) -> MainPrefs,
    modifier: Modifier = Modifier,
    toSummary: @Composable (String) -> String = toLabel,
    toSupportingText: @Composable (String) -> String? = { null },
    lockedCheckedItems: Set<String> = emptySet(),
    unavailableItems: Set<String> = emptySet(),
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    var checkedSet by remember(checkedValues) { mutableStateOf(checkedValues) }
    val effectiveChecked = remember(checkedSet, lockedCheckedItems, unavailableItems) {
        lockedCheckedItems + (checkedSet - unavailableItems)
    }
    val orderedValues = remember(checkedValues, values, canReorder) {
        if (canReorder) checkedValues + (values - checkedValues) else values
    }

    ListItem(
        modifier = modifier,
        enabled = enabled,
        checked = expanded,
        colors = ListItemDefaults.myCheckableItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        onCheckedChange = { expanded = it },
        supportingContent = {
            Text(
                text = effectiveChecked.map { toSummary(it) }.joinToString()
                    .ifEmpty { stringResource(Res.string.nothing) },
            )
        },
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text)
            Icon(
                imageVector = Icons.ArrowDropDown,
                contentDescription = null,
            )
            Box {
                if (expanded) {
                    PanoDropdownMenu(
                        expanded = true,
                        onDismissRequest = {
                            Stuff.appScope.launch { mainPrefs.updateData { it.copyToSave(checkedSet - lockedCheckedItems) } }
                            expanded = false
                        }
                    ) {
                        orderedValues.forEachIndexed { index, value ->
                            val isLockedChecked = value in lockedCheckedItems
                            val isUnavailable = value in unavailableItems
                            val checked = isLockedChecked || (!isUnavailable && value in checkedSet)

                            checkableItem(
                                text = { Text(text = toLabel(value)) },
                                supportingText = { toSupportingText(value)?.let { Text(it) } },
                                enabled = !isLockedChecked && !isUnavailable,
                                checked = checked,
                                onCheckedChange = {
                                    val newCheckedSet = if (it) {
                                        checkedSet + value
                                    } else {
                                        checkedSet - value
                                    }

                                    checkedSet = if (canReorder) {
                                        newCheckedSet
                                    } else {
                                        values intersect newCheckedSet
                                    }
                                },
                                trailingContent = if (checked) {
                                    {
                                        val pos = remember(effectiveChecked) {
                                            (effectiveChecked.indexOf(value) + 1).format()
                                        }
                                        Text(text = pos)
                                    }
                                } else null
                            )

                            if (index < values.size - 1) {
                                custom {
                                    Spacer(modifier = Modifier.height(MenuDefaults.GroupSpacing))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AppIconsPref(
    packageNames: Set<String>,
    modifier: Modifier = Modifier,
    title: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val maxIcons = 7
    var appItems by remember { mutableStateOf<List<AppItem>>(emptyList()) }

    LaunchedEffect(packageNames) {
        val items = mutableListOf<AppItem>()

        for (packageName in packageNames) {
            val label = PlatformStuff.loadApplicationLabel(packageName)
            if (label.isNotEmpty() || PlatformStuff.isDesktop) {
                items.add(AppItem(packageName, label))
            }
            if (items.size >= maxIcons) break
        }

        appItems = items
    }

    ListItem(
        modifier = modifier,
        enabled = enabled,
        onClick = onClick,
        colors = ListItemDefaults.myCheckableItemColors(),
        supportingContent = {
            if (packageNames.isEmpty()) {
                Text(stringResource(Res.string.no_apps_enabled))
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .height(24.dp)
                ) {
                    appItems.forEach {
                        AppIcon(
                            appItem = it,
                            modifier = Modifier
                                .size(24.dp)
                        )
                    }
                }
            }
        }
    ) {
        Text(title)
    }
}

@Composable
fun SliderPref(
    text: String,
    value: Float,
    copyToSave: MainPrefs.(Int) -> MainPrefs,
    default: Int?,
    min: Int,
    max: Int,
    increments: Int,
    stringRepresentation: (Int) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val state = rememberSliderState(
        value = value,
        trackRange = min.toFloat()..max.toFloat(),
        steps = ((max - min) / increments) - 1,
    )
    LaunchedEffect(value) {
        state.value = value
    }

    ListItem(
        modifier = modifier,
        colors = ListItemDefaults.myCheckableItemColors(),
        supportingContent = if (!PlatformStuff.isTv) {
            {
                Slider(
                    state = state,
                    onValueChange = { state.value = it },
                    onValueChangeFinished = {
                        Stuff.appScope.launch { mainPrefs.updateData { it.copyToSave(state.value.roundToInt()) } }
                    },
                    enabled = enabled,
                )
            }
        } else null,
        trailingContent = if (default != null || PlatformStuff.isTv) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (PlatformStuff.isTv) {
                        SplitButtonLayout(
                            leadingButton = {
                                SplitButtonDefaults.OutlinedLeadingButton(
                                    onClick = {
                                        state.value -= increments
                                        Stuff.appScope.launch {
                                            mainPrefs.updateData {
                                                it.copyToSave(
                                                    state.value.roundToInt()
                                                )
                                            }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.KeyboardArrowLeftAutoMirrored,
                                        contentDescription = stringResource(Res.string.move_left),
                                    )
                                }
                            },
                            trailingButton = {
                                SplitButtonDefaults.OutlinedTrailingButton(
                                    onCheckedChange = {
                                        state.value += increments
                                        Stuff.appScope.launch {
                                            mainPrefs.updateData {
                                                it.copyToSave(
                                                    state.value.roundToInt()
                                                )
                                            }
                                        }
                                    },
                                    checked = false,
                                ) {
                                    Icon(
                                        imageVector = Icons.KeyboardArrowRightAutoMirrored,
                                        contentDescription = stringResource(Res.string.move_right),
                                    )
                                }
                            },
                        )
                    }

                    if (default != null) {
                        IconButtonWithTooltip(
                            enabled = enabled && state.value.roundToInt() != default,
                            icon = Icons.ResetSettings,
                            contentDescription = stringResource(Res.string.reset),
                            onClick = {
                                Stuff.appScope.launch { mainPrefs.updateData { it.copyToSave(default) } }
                            },
                        )
                    }
                }
            }
        } else null,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringRepresentation(state.value.roundToInt()),
            )
        }
    }
}

@Composable
fun AccountPref(
    title: String,
    type: AccountType,
    userAccount: UserAccountSerializable?,
    onNavigate: (PanoRoute) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dropdownShown by remember { mutableStateOf(false) }

    ListItem(
        modifier = modifier.alpha(if (userAccount?.canScrobble == false) 0.5f else 1f),
        onClick = {
            if (userAccount == null) {
                onNavigate(LoginDestinations.route(type))
            } else {
                dropdownShown = !dropdownShown
            }
        },
        colors = ListItemDefaults.myCheckableItemColors(),
        verticalAlignment = Alignment.CenterVertically,
        supportingContent = if (userAccount != null) {
            {
                var text =
                    stringResource(Res.string.pref_logout) + " [" + userAccount.user.name + "]"

                if (!userAccount.canScrobble) {
                    text += " • " + stringResource(Res.string.scrobbler_off)
                }

                Text(text)
            }
        } else null
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title)

            if (userAccount != null) {
                Icon(
                    imageVector = Icons.ArrowDropDown,
                    contentDescription = null,
                )

                if (dropdownShown) {
                    Box {
                        PanoDropdownMenu(
                            expanded = true,
                            onDismissRequest = {
                                dropdownShown = false
                            }
                        ) {
                            item(
                                text = {
                                    Text(
                                        stringResource(Res.string.pref_logout),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Logout,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                },
                                onClick = {
                                    dropdownShown = false
                                    Stuff.appScope.launch {
                                        Scrobblables.deleteAllByType(type)
                                    }
                                }
                            )

                            item(
                                text = {
                                    Text(
                                        stringResource(
                                            if (userAccount.canScrobble)
                                                Res.string.scrobbler_on
                                            else
                                                Res.string.scrobbler_off
                                        )
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (userAccount.canScrobble)
                                            Icons.ToggleOn
                                        else
                                            Icons.ToggleOff,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    dropdownShown = false
                                    Stuff.appScope.launch {
                                        PlatformStuff.mainPrefs.updateData { p ->
                                            // Use the current account: token refresh may have updated it
                                            // since this menu was composed.
                                            p.copy(scrobbleAccounts = p.scrobbleAccounts.map {
                                                if (it.type == type) it.copy(canScrobble = !it.canScrobble) else it
                                            })
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
