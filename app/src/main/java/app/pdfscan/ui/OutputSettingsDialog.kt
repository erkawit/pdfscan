package app.pdfscan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pdfscan.data.Dpi
import app.pdfscan.data.Paper
import app.pdfscan.data.PdfType
import kotlin.math.roundToInt

/** Resolution (DPI) and PDF type used for every exported PDF. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OutputSettingsDialog(vm: MainViewModel, onDismiss: () -> Unit) {
    var custom by remember { mutableStateOf(vm.dpi !in Dpi.PRESETS) }
    var preset by remember { mutableStateOf(if (vm.dpi in Dpi.PRESETS) vm.dpi else Dpi.DEFAULT) }
    var customText by remember { mutableStateOf(if (vm.dpi in Dpi.PRESETS) "" else vm.dpi.toString()) }
    var type by remember { mutableStateOf(vm.pdfType) }

    val customValue = customText.toIntOrNull()
    val customOk = customValue != null && customValue in Dpi.MIN..Dpi.MAX
    val dpi = if (custom) customValue ?: 0 else preset
    val valid = !custom || customOk

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ความละเอียดและชนิด PDF") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("ความละเอียด (DPI)", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Dpi.PRESETS.forEach { v ->
                        FilterChip(
                            selected = !custom && preset == v,
                            onClick = { custom = false; preset = v },
                            label = { Text("$v") }
                        )
                    }
                    FilterChip(selected = custom, onClick = { custom = true }, label = { Text("กำหนดเอง") })
                }
                if (custom) {
                    OutlinedTextField(
                        value = customText,
                        onValueChange = { t -> customText = t.filter { it.isDigit() }.take(4) },
                        label = { Text("DPI (${Dpi.MIN}–${Dpi.MAX})") },
                        singleLine = true,
                        isError = customText.isNotEmpty() && !customOk,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (valid && dpi > 0) {
                    val w = (Paper.A4.shortPt / 72 * dpi).roundToInt()
                    val h = (Paper.A4.longPt / 72 * dpi).roundToInt()
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "A4 ที่ $dpi dpi = $w × $h พิกเซล" +
                            if (dpi > 300) "\nยิ่งสูงไฟล์ยิ่งใหญ่และประมวลผลนานขึ้น" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text("ชนิด PDF", fontWeight = FontWeight.SemiBold)
                PdfType.entries.forEach { t ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { type = t }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = type == t, onClick = { type = t })
                        Column {
                            Text(t.label)
                            Text(
                                t.detail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "ใช้กับหน้าที่สแกนใหม่ และทุกครั้งที่บันทึก/แชร์ PDF (หน้าเดิมจะถูกปรับเป็นความละเอียดใหม่ให้อัตโนมัติ)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { vm.setOutput(dpi, type); onDismiss() }) { Text("บันทึก") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("ยกเลิก") } }
    )
}
