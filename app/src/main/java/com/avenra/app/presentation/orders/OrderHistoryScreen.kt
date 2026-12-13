package com.avenra.app.presentation.orders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import com.avenra.app.domain.model.OrderHistoryItem
import com.avenra.app.ui.components.CardContainer
import com.avenra.app.ui.components.EmptyState
import com.avenra.app.ui.components.ErrorState
import com.avenra.app.ui.components.LoadingState
import com.avenra.app.ui.components.ScreenTopAppBar
import com.avenra.app.ui.theme.Primary
import com.avenra.app.ui.theme.Spacing
import com.avenra.app.ui.theme.SurfaceVariant
import com.avenra.app.ui.theme.TextSecondary
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@Composable
fun OrderHistoryScreen(
    onBackClick: () -> Unit,
    viewModel: OrderHistoryViewModel = viewModel(factory = OrderHistoryViewModel.Factory(LocalContext.current))
) {
    val uiState by viewModel.uiState.collectAsState()
    Scaffold(topBar = { ScreenTopAppBar(title = "Order History", onBackClick = onBackClick) }) { padding ->
        val content = Modifier.fillMaxSize().padding(padding)
        when (val state = uiState) {
            OrderHistoryUiState.Loading -> LoadingState(modifier = content, message = "Loading orders...")
            OrderHistoryUiState.Empty -> EmptyState(
                title = "No orders yet",
                message = "Your orders will appear here after checkout.",
                modifier = content
            )
            is OrderHistoryUiState.Error -> ErrorState(
                title = "Couldn’t load orders",
                message = state.message,
                onRetry = viewModel::retry,
                modifier = content
            )
            is OrderHistoryUiState.Success -> {
                val dateFormat = remember {
                    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())
                }
                LazyColumn(
                    modifier = content,
                    contentPadding = PaddingValues(Spacing.medium),
                    verticalArrangement = Arrangement.spacedBy(Spacing.medium)
                ) {
                    items(state.orders, key = { it.orderId }) { order ->
                        OrderSummary(order, dateFormat.format(order.createdAt))
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderSummary(order: OrderHistoryItem, date: String) {
    CardContainer {
        Column(Modifier.padding(Spacing.medium), verticalArrangement = Arrangement.spacedBy(Spacing.small)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = order.orderReference,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Surface(shape = RoundedCornerShape(50), color = SurfaceVariant) {
                    Text(
                        text = order.status.lowercase().replaceFirstChar { it.titlecase() },
                        modifier = Modifier.padding(horizontal = Spacing.small, vertical = Spacing.xSmall),
                        color = Primary,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            Text(date, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Total", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = String.format(Locale.US, "%.2f %s", order.finalTotal, order.currency),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = Primary
                )
            }
        }
    }
}
