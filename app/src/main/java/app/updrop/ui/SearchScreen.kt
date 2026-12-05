package app.updrop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.updrop.data.Abi
import app.updrop.data.DeviceInfo
import app.updrop.data.SearchHit

/** Search Farsroid from inside Updrop, peek at an app's page, and start watching it. */
@Composable
fun SearchScreen(vm: MainViewModel) {
    val s by vm.search.collectAsState()
    val apps by vm.apps.collectAsState()
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (s.hits.isEmpty() && s.query.isBlank()) requester.requestFocus() }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        Row(Modifier.padding(start = 6.dp, end = 16.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = vm::closeSearch) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = C.Text) }
            OutlinedTextField(
                value = s.query, onValueChange = vm::typeQuery,
                modifier = Modifier.weight(1f).focusRequester(requester), singleLine = true,
                placeholder = { Text("Search Farsroid apps", color = C.Dim) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = C.Glow) },
                trailingIcon = { if (s.query.isNotEmpty()) IconButton(onClick = { vm.typeQuery("") }) { Icon(Icons.Rounded.Close, "Clear", tint = C.Dim) } },
                textStyle = TextStyle(textDirection = TextDirection.Content, fontSize = 15.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); vm.runSearch() }),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = C.Glow, unfocusedBorderColor = C.Stroke, cursorColor = C.Glow,
                    focusedTextColor = C.Text, unfocusedTextColor = C.Text, focusedContainerColor = C.Card, unfocusedContainerColor = C.Card,
                ),
            )
        }
        ScanBar(s.loading, Modifier.fillMaxWidth().padding(top = 10.dp).height(2.dp))
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            s.error?.let { e -> item { Message("Search didn't work", "$e\nCheck your connection, then press search again.") } }
            if (!s.loading && s.error == null && s.searched && s.hits.isEmpty()) item { Message("No apps found", "Try the English name, or fewer words.") }
            if (!s.searched && !s.loading && s.hits.isEmpty()) item { Message("Find an app", "Type a name in English or Persian. Results come straight from Farsroid.") }
            itemsIndexed(s.hits, key = { _, h -> h.url }) { i, h ->
                HitRow(h, apps.any { it.pageUrl == h.url }, Modifier.enter(i, once = "hit:${s.generation}:${h.url}")) { focus.clearFocus(); vm.peek(h) }
            }
            if (s.hasMore) item(key = "more") {
                LaunchedEffect(s.page) { vm.loadMore() }
                Text("Loading more…", color = C.Dim, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
            }
        }
    }
    PeekSheet(vm)
}

@Composable
private fun Message(title: String, text: String) {
    Column(Modifier.fillMaxWidth().padding(top = 60.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Rounded.Search, null, tint = C.Green, modifier = Modifier.size(44.dp))
        Text(title, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
        Text(text, color = C.Dim, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun HitRow(h: SearchHit, watching: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier.fillMaxWidth().pressScale(src).clip(shape).background(C.Card).border(1.dp, if (watching) C.Green.copy(alpha = 0.6f) else C.Stroke, shape)
            .clickable(src, indication = null, onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(h.iconUrl, 52.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(h.name, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (h.faName.isNotBlank()) Text(h.faName, color = C.Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(textDirection = TextDirection.Content))
        }
        Column(horizontalAlignment = Alignment.End) {
            h.rating?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Star, null, tint = C.Lime, modifier = Modifier.size(13.dp))
                    Text(" $it", color = C.Text, fontSize = 12.sp)
                }
            }
            if (watching) Text("Watching", color = C.Glow, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** A look inside the app's page before watching it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeekSheet(vm: MainViewModel) {
    val peek = vm.peek.collectAsState().value ?: return
    val apps by vm.apps.collectAsState()
    val watching = apps.any { it.pageUrl == peek.hit.url }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = vm::closePeek, sheetState = sheet, containerColor = C.Card, scrimColor = Color.Black.copy(alpha = 0.7f)) {
        Column(Modifier.padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(peek.hit.iconUrl, 56.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(peek.hit.name, color = C.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                    Text(peek.info?.version?.let { "Version $it" } ?: if (peek.error == null) "Reading the page…" else "", color = C.Glow, fontSize = 13.sp)
                }
            }
            ScanBar(peek.info == null && peek.error == null, Modifier.fillMaxWidth().padding(top = 12.dp).height(2.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 8.dp)) {
                peek.error?.let { Text(it, color = C.Warn, fontSize = 13.sp) }
                peek.info?.let { p ->
                    val installed = remember(p) { DeviceInfo.installed(vm.getApplication(), p.packageName) }
                    installed?.let { Text("Installed on this phone: ${it.versionName}", color = C.Dim, fontSize = 13.sp) }
                    if (p.variants.isEmpty()) Text("This page has no Android download files.", color = C.Warn, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    p.variants.forEach { v ->
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(v.labelIn(peek.hit.name), color = C.Text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Chip(Abi.pretty(v.abi), if (v.abi == null || v.abi in DeviceInfo.supportedAbis) C.Glow else C.Bad)
                            v.size?.let { Chip(it) }
                        }
                    }
                    p.changelog.take(4).forEach {
                        Text(it, color = C.Dim, fontSize = 12.sp, style = TextStyle(textDirection = TextDirection.Content), modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            val usable = peek.info?.variants?.isNotEmpty() == true
            when {
                watching -> BigButton("Open", true) { vm.closePeek(); vm.openApp(peek.hit.url) }
                usable -> BigButton(if (peek.adding) "Adding…" else "Watch this app", true) { vm.watchPeeked() }
                else -> BigButton("Close", false) { vm.closePeek() }
            }
        }
    }
}
