package com.sopifo.printagent.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sopifo.printagent.data.db.PrinterConfigEntity
import com.sopifo.printagent.data.db.PrinterProtocol
import com.sopifo.printagent.data.db.PrinterRole
import com.sopifo.printagent.print.SendSpeed
import com.sopifo.printagent.ui.AgentViewModel
import com.sopifo.printagent.ui.BondedDevice

@Composable
fun PrintersScreen(vm: AgentViewModel) {
    val context = LocalContext.current
    val configs by vm.printerConfigs.collectAsStateWithLifecycle()
    val status by vm.printerStatus.collectAsStateWithLifecycle()
    val bonded by vm.bondedDevices.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf<PrinterRole?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenTitle("Printers")
        Text("Bluetooth only. Pair printers in Android Bluetooth settings, then choose them here.", style = MaterialTheme.typography.bodySmall)
        for (role in PrinterRole.entries) {
            val config = configs.firstOrNull { it.role == role }
            SectionCard(title = if (role == PrinterRole.RECEIPT) "Receipt printer" else "Label printer") {
                StatusRow("Status", printerStateText(status[role]), printerStateGood(status[role]))
                if (config == null) {
                    Text("Not configured")
                } else {
                    StatusRow("Name", config.name)
                    StatusRow(if (com.sopifo.printagent.print.NetworkPrinter.isNetwork(config.macAddress)) "Network address" else "Bluetooth MAC", config.macAddress)
                    PrinterSettings(config, vm::updatePrinterSettings, onCalibrate = { vm.calibrateLabels(role) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.loadBondedDevices(); picking = role }, modifier = Modifier.testTag("choose_${role.name.lowercase()}")) {
                        Text(if (config == null) "Choose printer" else "Change")
                    }
                    if (config != null) OutlinedButton(onClick = { vm.removePrinter(role) }) { Text("Remove") }
                }
            }
        }
        OutlinedButton(onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }) {
            Text("Open Bluetooth settings")
        }
    }

    picking?.let { role ->
        AlertDialog(
            onDismissRequest = { picking = null },
            title = { Text("Choose ${if (role == PrinterRole.RECEIPT) "receipt" else "label"} printer") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (bonded.isEmpty()) Text("No paired devices found.")
                    bonded.forEach { device ->
                        Column(
                            Modifier.fillMaxWidth().clickable {
                                savePicked(vm, role, device)
                                picking = null
                            }.padding(vertical = 10.dp),
                        ) {
                            Text(device.name)
                            Text(device.address, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = null }) { Text("Close") } },
        )
    }
}

private fun savePicked(vm: AgentViewModel, role: PrinterRole, device: BondedDevice) = when (role) {
    PrinterRole.RECEIPT -> vm.savePrinter(role, device, PrinterProtocol.ESC_POS)
    PrinterRole.LABEL -> vm.savePrinter(role, device, PrinterProtocol.TSPL)
}

@Composable
private fun PrinterSettings(config: PrinterConfigEntity, onChange: (PrinterConfigEntity) -> Unit, onCalibrate: () -> Unit) {
    SendSpeedSlider(config, onChange)
    Text("Command language", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = config.protocol == PrinterProtocol.ESC_POS, onClick = { onChange(config.copy(protocol = PrinterProtocol.ESC_POS)) }, label = { Text("ESC/POS") })
        FilterChip(selected = config.protocol == PrinterProtocol.TSPL, onClick = { onChange(config.copy(protocol = PrinterProtocol.TSPL)) }, label = { Text("TSPL") })
    }
    if (config.protocol == PrinterProtocol.ESC_POS) {
        Text("Paper width", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (mm in listOf(58, 80)) {
                FilterChip(
                    selected = config.paperWidthMm == mm,
                    onClick = { onChange(config.copy(paperWidthMm = mm)) },
                    label = { Text("$mm mm") },
                    modifier = Modifier.testTag("paper_$mm"),
                )
            }
        }
        if (config.paperWidthMm == null) {
            Text(
                "Not set: receipts print exactly as received. Choose the paper loaded in this printer so wider receipts shrink to fit instead of being cut off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    if (config.protocol == PrinterProtocol.TSPL) LabelGapSettings(config, onChange, onCalibrate)
    // Layout size comes from the dashboard (the job image is rendered at that size).
    Text("Receipt and label layout size are set in the dashboard.", style = MaterialTheme.typography.bodySmall)
}

/**
 * The label roll loaded in a TSPL printer: the gap between labels (0 = continuous paper), or a
 * black mark on the back. Calibrate has the printer measure it itself (GAPDETECT / BLINEDETECT).
 */
@Composable
private fun LabelGapSettings(config: PrinterConfigEntity, onChange: (PrinterConfigEntity) -> Unit, onCalibrate: () -> Unit) {
    Text(if (config.labelBlackMark) "Black mark height" else "Gap between labels", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (mm in GAP_CHOICES_MM) {
            FilterChip(
                selected = config.labelGapMm == mm,
                onClick = { onChange(config.copy(labelGapMm = mm)) },
                label = { Text(if (mm == 0 && !config.labelBlackMark) "None" else "$mm mm") },
                modifier = Modifier.testTag("gap_$mm"),
            )
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Black mark roll", style = MaterialTheme.typography.bodyMedium)
            Text("Labels with a black line on the back instead of a gap.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(
            checked = config.labelBlackMark,
            onCheckedChange = { onChange(config.copy(labelBlackMark = it)) },
            modifier = Modifier.testTag("black_mark"),
        )
    }
    Text(
        "Most label rolls have a 2 or 3 mm gap — measure the space between two labels. Choose None for continuous paper.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedButton(onClick = onCalibrate, modifier = Modifier.testTag("calibrate_labels")) { Text("Calibrate") }
    Text(
        "Labels stopping in the wrong place? Calibrate: the printer feeds a few blank labels and measures them.",
        style = MaterialTheme.typography.bodySmall,
    )
}

private val GAP_CHOICES_MM = listOf(0, 1, 2, 3, 4, 5, 6)

/** Bluetooth send speed: slower for small portable printers that drop labels sent too fast. */
@Composable
private fun SendSpeedSlider(config: PrinterConfigEntity, onChange: (PrinterConfigEntity) -> Unit) {
    val steps = SendSpeed.STEPS
    val saved = steps.indexOfFirst { it >= config.sendSpeedKbps }.takeIf { it >= 0 } ?: steps.lastIndex
    // Follows the finger while dragging; saved when released.
    var index by remember(config.role, config.sendSpeedKbps) { mutableIntStateOf(saved) }
    Text("Send speed", style = MaterialTheme.typography.labelLarge)
    Text(SendSpeed.label(steps[index]), style = MaterialTheme.typography.bodyMedium)
    Slider(
        value = index.toFloat(),
        onValueChange = { index = it.toInt().coerceIn(0, steps.lastIndex) },
        onValueChangeFinished = { if (steps[index] != config.sendSpeedKbps) onChange(config.copy(sendSpeedKbps = steps[index])) },
        valueRange = 0f..steps.lastIndex.toFloat(),
        steps = steps.size - 2,
        modifier = Modifier.testTag("send_speed_${config.role.name.lowercase()}"),
    )
    Text(
        "Lower it if prints sometimes don't come out at all (common on small portable label printers). Higher prints faster.",
        style = MaterialTheme.typography.bodySmall,
    )
}
