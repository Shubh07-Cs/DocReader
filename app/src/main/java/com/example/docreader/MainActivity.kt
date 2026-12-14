package com.example.docreader

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.example.docreader.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        handleIntent(intent)
        
        // Safely check for updates in the background
        com.example.docreader.utils.GitHubUpdateManager.checkForUpdates(this)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        if (intent?.action == android.content.Intent.ACTION_VIEW) {
            val uri = intent.data
            if (uri != null) {
                val mimeType = contentResolver.getType(uri) ?: ""
                val fileName = getFileName(uri)?.lowercase() ?: ""
                
                val fileType = com.example.docreader.data.FileTypeDetector.detect(this, uri, getFileName(uri), mimeType)

                if (fileType != com.example.docreader.data.FileType.UNKNOWN) {
                    val bundle = Bundle().apply {
                        putString("documentUri", uri.toString())
                        putString("documentType", fileType.name)
                        putString("documentName", getFileName(uri) ?: "Document")
                        putBoolean("isBookmarked", false)
                    }

                    // Navigate to ReaderFragment
                    val navHostFragment = supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? androidx.navigation.fragment.NavHostFragment
                    val navController = navHostFragment?.navController
                    navController?.navigate(R.id.readerFragment, bundle)
                } else {
                    android.widget.Toast.makeText(this, "DocReader can't open this type of file", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun getFileName(uri: android.net.Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            val cursor = contentResolver.query(uri, null, null, null, null)
            try {
                if (cursor != null && cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        result = cursor.getString(index)
                    }
                }
            } finally {
                cursor?.close()
            }
        }
        if (result == null) {
            result = uri.path
            val cut = result?.lastIndexOf('/')
            if (cut != null && cut != -1) {
                result = result?.substring(cut + 1)
            }
        }
        return result
    }
}