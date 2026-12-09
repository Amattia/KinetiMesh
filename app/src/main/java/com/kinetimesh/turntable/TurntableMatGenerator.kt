package com.kinetimesh.turntable

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import com.kinetimesh.R
import java.io.File
import java.io.FileOutputStream
import kotlin.math.cos
import kotlin.math.sin

object TurntableMatGenerator {

    private const val PT_PER_MM = 72f / 25.4f
    const val MAT_RADIUS_MM = 90f

    /**
     * Generates an exact-scale A4 PDF (595x842 pt) with the 8-marker calibration ring
     * (R = 90 mm) and opens the Android share/print sheet.
     */
    fun generateAndShareMatPdf(context: Context) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val pdfFile = File(exportDir, "tappetino_scanner3d_A4.pdf")

        val pageWidth = 595   // 210 mm in pt
        val pageHeight = 842  // 297 mm in pt

        val doc = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, 1).create()
        val page = doc.startPage(pageInfo)
        val canvas = page.canvas

        canvas.drawColor(Color.WHITE)

        val cx = pageWidth * 0.5f
        val cy = pageHeight * 0.48f
        val ringR = MAT_RADIUS_MM * PT_PER_MM

        // Light guide circle for object placement (R = 72 mm)
        val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.LTGRAY
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
        }
        canvas.drawCircle(cx, cy, 72f * PT_PER_MM, guidePaint)

        // Center cross
        canvas.drawLine(cx - 10f, cy, cx + 10f, cy, guidePaint)
        canvas.drawLine(cx, cy - 10f, cx, cy + 10f, guidePaint)

        // 8 dark circular markers counter-clockwise from above (screen Y is down -> negate sin)
        val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }

        for (i in 0 until 8) {
            val theta = (2.0 * Math.PI * i) / 8.0
            val mx = cx + (ringR * cos(theta)).toFloat()
            val my = cy - (ringR * sin(theta)).toFloat()
            val rMm = if (i == 0) 9.5f else 5.5f
            canvas.drawCircle(mx, my, rMm * PT_PER_MM, markerPaint)
        }

        // Labels & 50 mm scale check bar
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            textSize = 11f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(
            context.getString(R.string.mat_pdf_title),
            cx,
            64f,
            textPaint
        )
        canvas.drawText(
            context.getString(R.string.mat_pdf_sub),
            cx,
            82f,
            textPaint
        )

        val barY = pageHeight - 70f
        val barHalf = 25f * PT_PER_MM
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            strokeWidth = 2f
        }
        canvas.drawLine(cx - barHalf, barY, cx + barHalf, barY, barPaint)
        canvas.drawLine(cx - barHalf, barY - 6f, cx - barHalf, barY + 6f, barPaint)
        canvas.drawLine(cx + barHalf, barY - 6f, cx + barHalf, barY + 6f, barPaint)
        canvas.drawText(context.getString(R.string.mat_pdf_scale), cx, barY + 18f, textPaint)

        doc.finishPage(page)
        FileOutputStream(pdfFile).use { doc.writeTo(it) }
        doc.close()

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", pdfFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.mat_share_title)))
    }
}
