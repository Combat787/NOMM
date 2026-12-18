package com.combat.nomm

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nuclearoptionmodmanager.composeapp.generated.resources.Res
import nuclearoptionmodmanager.composeapp.generated.resources.arrow_right_24px
import org.jetbrains.compose.resources.painterResource

@Composable
fun <T> ListScreen(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String = "Search mods...",
    emptyMessage: String = "Nothing here. huh",
    emptyContent: (@Composable () -> Unit)? = null,
    buttons: @Composable (RowScope.() -> Unit),
    items: List<T>,
    groupedItems: List<ListGroup<T>>? = null,
    defaultCollapsed: Boolean = false,
    key: ((T) -> Any)? = null,
    itemContent: @Composable (LazyItemScope.(T) -> Unit)
) {
    val state = rememberLazyListState()
    val collapsedGroups = remember(defaultCollapsed) { mutableStateMapOf<String, Boolean>() }

    val isScrollable by remember {
        derivedStateOf {
            state.layoutInfo.visibleItemsInfo.size < state.layoutInfo.totalItemsCount ||
                    state.firstVisibleItemScrollOffset > 0
        }
    }
    val hasNoItems = if (groupedItems != null) groupedItems.isEmpty() else items.isEmpty()

    Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            state = state,
        ) {
            stickyHeader {
                Row(
                    modifier = Modifier.padding(top = 16.dp).height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SearchBar(
                        query = query,
                        onQueryChange = onQueryChange,
                        placeholder = placeholder,
                    )
                    buttons.invoke(this)
                }
            }

            if (hasNoItems) {
                item {
                    if (emptyContent != null) {
                        emptyContent()
                    } else {
                        SelectionContainer {
                            Text(
                                emptyMessage,
                                modifier = Modifier.padding(horizontal = 16.dp),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else if (groupedItems != null) {
                groupedItems.forEach { group ->
                    val isCollapsed = collapsedGroups[group.key] ?: defaultCollapsed
                    item(key = "group_header_${group.key}") {
                        Surface(
                            onClick = { collapsedGroups[group.key] = !isCollapsed },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    painter = painterResource(Res.drawable.arrow_right_24px),
                                    contentDescription = if (isCollapsed) "Expand group" else "Collapse group",
                                    modifier = Modifier
                                        .size(20.dp)
                                        .rotate(if (isCollapsed) 0f else 90f)
                                )
                                Text(
                                    text = group.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = group.items.size.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                    if (!isCollapsed) {
                        items(
                            items = group.items,
                            key = if (key != null) { item -> "${group.key}:${key(item)}" } else null,
                            itemContent = itemContent
                        )
                    }
                }
            } else {
                items(items, key = key, itemContent = itemContent)
            }
        }
        if (isScrollable) {
            VerticalScrollbar(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(8.dp)
                    .padding(vertical = 16.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                adapter = rememberScrollbarAdapter(state),
                style = defaultScrollbarStyle().copy(
                    unhoverColor = MaterialTheme.colorScheme.outline,
                    hoverColor = MaterialTheme.colorScheme.primary,
                    thickness = 8.dp,
                    shape = CircleShape
                )
            )
        }
    }
}
