package com.example.docreader.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.example.docreader.R
import com.example.docreader.utils.GitHubUpdateManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class AboutFragment : Fragment() {

    private val repoUrl = "https://github.com/Shubh07-Cs/DocReader"

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_about, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        view.findViewById<androidx.appcompat.widget.Toolbar>(R.id.aboutToolbar)
            .setNavigationOnClickListener { findNavController().navigateUp() }

        val info = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0) } catch (_: Throwable) { null }
        val name = info?.versionName ?: "?"
        @Suppress("DEPRECATION")
        val code: Long = when {
            info == null -> 0L
            android.os.Build.VERSION.SDK_INT >= 28 -> info.longVersionCode
            else -> info.versionCode.toLong()
        }
        view.findViewById<TextView>(R.id.aboutVersion).text = "Version $name ($code)"

        view.findViewById<View>(R.id.rowUpdate).setOnClickListener {
            Toast.makeText(ctx, "Checking…", Toast.LENGTH_SHORT).show()
            activity?.let { GitHubUpdateManager.checkForUpdates(it, manual = true) }
        }
        view.findViewById<View>(R.id.rowSource).setOnClickListener { open(repoUrl) }
        view.findViewById<View>(R.id.rowCreator).setOnClickListener { open("https://github.com/Shubh07-Cs") }
        view.findViewById<View>(R.id.rowIssue).setOnClickListener { open("$repoUrl/issues") }
        view.findViewById<View>(R.id.rowLicenses).setOnClickListener {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Open-source licences")
                .setMessage(LICENCES)
                .setPositiveButton("Close", null)
                .show()
        }
    }

    private fun open(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: Throwable) { Toast.makeText(context, "No app can open this link", Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val LICENCES = "MuPDF (Artifex) - AGPL-3.0. DocReader's source code is public at github.com/Shubh07-Cs/DocReader.\n\n" +
            "Apache POI - Apache 2.0\n" +
            "Markwon - Apache 2.0\n" +
            "PhotoView - Apache 2.0\n" +
            "Junrar - UnRAR licence\n" +
            "Google ML Kit text recognition - Google ML Kit terms\n" +
            "AndroidX, Material Components, Room - Apache 2.0"
    }
}
