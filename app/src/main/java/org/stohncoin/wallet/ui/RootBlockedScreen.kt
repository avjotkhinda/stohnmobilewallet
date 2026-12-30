package org.stohncoin.wallet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shown instead of the wallet when the device is rooted. */
@Composable
fun RootBlockedScreen(reasons: List<String> = emptyList()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF02070D))
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = Color(0xFFFF665F),
            modifier = Modifier.height(64.dp)
        )
        Spacer(modifier = Modifier.height(24.dp))
        Text("Device is rooted", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            "Stohn Wallet does not run on a rooted device. Root access can expose the wallet and its keys. Remove root or use a different device.",
            fontSize = 14.sp,
            color = Color(0xFF9CA3AF)
        )
        if (reasons.isNotEmpty()) {
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                "Blocked because:",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Spacer(modifier = Modifier.height(8.dp))
            reasons.forEach { reason ->
                Text(
                    "• $reason",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFFCA5A5)
                )
            }
        }
    }
}
