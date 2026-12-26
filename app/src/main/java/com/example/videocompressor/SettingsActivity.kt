package com.example.videocompressor

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.videocompressor.databinding.ActivitySettingsBinding

/**
 * 識別文字列 / 元動画の自動削除 / 自動圧縮の実行時間帯に加えて、
 * 「自動軽量化（フォルダ監視での夜間+充電中バックグラウンド圧縮）」の
 * 対象フォルダ選択・有効化・実行条件を設定する画面。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    private var autoStartMinutes: Int = SettingsStore.DEFAULT_START_MINUTES
    private var autoEndMinutes: Int = SettingsStore.DEFAULT_END_MINUTES
    /** 選択中の監視対象フォルダ(複数選択できる。SAFツリーURI文字列のリスト) */
    private val selectedAutoFolderUris = mutableListOf<String>()

    // フォルダ選択（Storage Access Framework）
    private val pickFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) onAutoFolderSelected(uri)
        }

    // 通知権限のリクエスト（Android 13+）。拒否されても機能自体は動作するが、結果が通知されない旨を伝える。
    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "通知を許可しないと、自動圧縮の完了結果が通知されません",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // レイアウトXMLのapp:navigationIcon属性がAAPTリンクで解決できない
        // 環境があったため、同じ設定をコード側で行う（HistoryActivityと同様）
        binding.toolbarSettings.navigationIcon =
            ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
        binding.toolbarSettings.setNavigationOnClickListener { finish() }

        binding.etCompressedSuffix.setText(SettingsStore.getCompressedSuffix(this))
        binding.switchDeleteOriginal.isChecked = SettingsStore.isDeleteOriginalEnabled(this)

        autoStartMinutes = SettingsStore.getAutoCompressStartMinutes(this)
        autoEndMinutes = SettingsStore.getAutoCompressEndMinutes(this)
        updateTimeButtonLabels()

        // この画面を開いた時点で通知権限を確認しておく。
        // (「今すぐ一括実行」を押した瞬間に初めて許可を求めると、ダイアログの応答待ちの間に
        //  処理が始まってしまい、初回だけ完了通知が出ないことがあるため)
        ensureNotificationPermission()

        // ---- 自動軽量化（フォルダ監視） ----
        selectedAutoFolderUris.clear()
        selectedAutoFolderUris.addAll(SettingsStore.getAutoCompressFolderUris(this))
        binding.switchAutoCompressEnabled.isChecked = SettingsStore.isAutoCompressEnabled(this)
        binding.switchAutoCompressRequireCharging.isChecked = SettingsStore.isAutoCompressRequireCharging(this)
        binding.switchAutoCompressWifiOnly.isChecked = SettingsStore.isAutoCompressWifiOnly(this)
        binding.etAutoCompressMinSizeMb.setText(
            SettingsStore.getAutoCompressMinSizeMb(this).takeIf { it > 0 }?.toString() ?: ""
        )
        checkRadioForAutoResolution(SettingsStore.getAutoCompressResolution(this))
        checkRadioForAutoQuality(SettingsStore.getAutoCompressQuality(this))
        binding.switchAutoCompressImages.isChecked = SettingsStore.isAutoCompressImagesEnabled(this)
        checkRadioForAutoImageEdge(SettingsStore.getAutoCompressImageMaxEdge(this))
        checkRadioForAutoCodec(SettingsStore.getAutoCompressCodec(this))
        checkRadioForAutoAudioBitrate(SettingsStore.getAutoCompressAudioBitrateKbps(this))
        binding.switchAutoCompressRemoveAudio.isChecked =
            SettingsStore.isAutoCompressRemoveAudio(this)
        binding.etAutoCompressExcludeKeywords.setText(
            SettingsStore.getAutoCompressExcludeKeywords(this).joinToString(", ")
        )
        binding.etAutoCompressMaxPerRun.setText(
            SettingsStore.getAutoCompressMaxPerRun(this).toString()
        )
        binding.etAutoCompressMinBattery.setText(
            SettingsStore.getAutoCompressMinBatteryPercent(this).toString()
        )
        updateAutoFolderList()

        // [FIX] 「保存」ボタンを押さなくても、画面上の値を変更した瞬間に自動で
        // SettingsStoreへ保存されるようにする。isRestoringUi中(↑の初期値反映中)は
        // まだユーザー操作ではないので保存をスキップする。
        isRestoringUi = false

        binding.btnSelectAutoFolder.setOnClickListener {
            pickFolderLauncher.launch(null)
        }

        binding.btnAutoStartTime.setOnClickListener {
            showTimePicker(autoStartMinutes) { minutes ->
                autoStartMinutes = minutes
                updateTimeButtonLabels()
                persistSettings()
            }
        }
        binding.btnAutoEndTime.setOnClickListener {
            showTimePicker(autoEndMinutes) { minutes ->
                autoEndMinutes = minutes
                updateTimeButtonLabels()
                persistSettings()
            }
        }

        binding.etCompressedSuffix.addTextChangedListener(afterTextChangedListener { persistSettings() })
        binding.etAutoCompressMinSizeMb.addTextChangedListener(afterTextChangedListener { persistSettings() })
        binding.etAutoCompressExcludeKeywords.addTextChangedListener(
            afterTextChangedListener { persistSettings() }
        )
        binding.etAutoCompressMaxPerRun.addTextChangedListener(
            afterTextChangedListener { persistSettings() }
        )
        binding.etAutoCompressMinBattery.addTextChangedListener(
            afterTextChangedListener { persistSettings() }
        )

        binding.switchDeleteOriginal.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.switchAutoCompressRequireCharging.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.switchAutoCompressWifiOnly.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.rgAutoCompressResolution.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.rgAutoCompressQuality.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.switchAutoCompressImages.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.rgAutoCompressImageEdge.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.rgAutoCompressCodec.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.rgAutoCompressAudioBitrate.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }
        binding.switchAutoCompressRemoveAudio.setOnCheckedChangeListener { _, _ -> persistIfNotRestoring() }

        binding.switchAutoCompressEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                ensureNotificationPermission()
                if (selectedAutoFolderUris.isEmpty()) {
                    Toast.makeText(this, "先に対象フォルダを選択してください", Toast.LENGTH_SHORT).show()
                }
            }
            persistIfNotRestoring()
        }

        binding.btnRunAutoCompressNow.setOnClickListener {
            runAutoCompressNow()
        }

        // 任意フォルダ(SDカード等)への保存で「更新日時」を書き換えるための権限。
        // 付与されたかどうかは設定画面に戻ってきたタイミングで判定し直す。
        binding.btnAllFilesAccess.setOnClickListener {
            openAllFilesAccessSettings()
        }

        // 明示的な保存操作をしたい人のために残しておくが、実際にはこのボタンを押さなくても
        // 上記の各リスナーで変更のたびに自動保存されている(念のための確認・確定用ボタン)。
        binding.btnSaveSettings.setOnClickListener {
            persistSettings()
            Toast.makeText(this, "設定を保存しました", Toast.LENGTH_SHORT).show()
        }
    }

    /** 初期値をUIへ反映している最中かどうか(true の間はリスナーからの自動保存を行わない)。 */
    private var isRestoringUi = true

    override fun onResume() {
        super.onResume()
        // 権限は別Activity(system settings)で変更されるため、復帰時に判定し直す
        refreshAllFilesAccessStatus()
    }

    /** 「すべてのファイルへのアクセス」の状態表示を更新する */
    private fun refreshAllFilesAccessStatus() {
        if (!::binding.isInitialized) return
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            android.os.Environment.isExternalStorageManager()
        binding.tvAllFilesAccessStatus.text =
            if (granted) "✓ 許可されています（撮影日時を完全に復元できます）"
            else "未許可（SDカードなど任意フォルダでは更新日時を変更できず、撮影日時が「保存した日」になります）"
        binding.btnAllFilesAccess.text = if (granted) "設定を開く（許可済み）" else "設定を開く"
    }

    /** システム設定の「すべてのファイルへのアクセス」画面を開く */
    private fun openAllFilesAccessSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } else {
                startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                )
            }
        } catch (e: Exception) {
            // 端末によっては activity が無いので、汎用の一覧画面へ落とす
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e2: Exception) {
                Toast.makeText(this, "権限設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun persistIfNotRestoring() {
        if (!isRestoringUi) persistSettings()
    }

    private fun afterTextChangedListener(onChanged: () -> Unit) = object : android.text.TextWatcher {
        override fun afterTextChanged(s: android.text.Editable?) {
            if (!isRestoringUi) onChanged()
        }
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
    }

    private fun onAutoFolderSelected(uri: Uri) {
        // アプリ再起動後もアクセスできるよう、永続的な権限を取得する
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            Toast.makeText(this, "フォルダへのアクセス権限を取得できませんでした", Toast.LENGTH_LONG).show()
            return
        }
        val uriString = uri.toString()
        if (!selectedAutoFolderUris.contains(uriString)) {
            selectedAutoFolderUris.add(uriString)
        }
        updateAutoFolderList()
        persistIfNotRestoring()
    }

    /** 対象フォルダを1つ外す(永続権限も解放する) */
    private fun removeAutoFolder(uriString: String) {
        selectedAutoFolderUris.remove(uriString)
        try {
            contentResolver.releasePersistableUriPermission(
                Uri.parse(uriString),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            // 権限が既に無い場合などは無視
        }
        updateAutoFolderList()
        persistIfNotRestoring()
    }

    /**
     * 選択済みフォルダの一覧を描画する。
     * 複数選択できるため、1行につき「パス表示 + 削除ボタン」の行を動的に組み立てる。
     */
    private fun updateAutoFolderList() {
        binding.tvAutoFolderPath.text = if (selectedAutoFolderUris.isEmpty()) {
            "対象フォルダ: 未選択"
        } else {
            "対象フォルダ: ${selectedAutoFolderUris.size}件"
        }

        val container = binding.layoutAutoFolderList
        container.removeAllViews()

        for (uriString in selectedAutoFolderUris) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val label = TextView(this).apply {
                val hasProfile = SettingsStore.getFolderProfile(this@SettingsActivity, uriString) != null
                text = (if (hasProfile) "★ " else "") + humanReadableFolderPath(Uri.parse(uriString))
                textSize = 13f
                setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        this@SettingsActivity, R.color.text_secondary
                    )
                )
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }

            val profileButton = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "個別設定"
                isAllCaps = false
                minWidth = 0
                setOnClickListener { showFolderProfileDialog(uriString) }
            }

            val removeButton = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "削除"
                isAllCaps = false
                minWidth = 0
                setOnClickListener { removeAutoFolder(uriString) }
            }

            row.addView(label)
            row.addView(profileButton)
            row.addView(removeButton)
            container.addView(row)
        }
    }

    // フォルダ個別設定ダイアログで使う選択肢(表示文字列と保存値)
    private val PROFILE_RESOLUTION_VALUES = listOf("original", "1080p", "720p", "480p")
    private val PROFILE_RESOLUTION_LABELS =
        listOf("解像度: 元のまま", "解像度: 1080p", "解像度: 720p", "解像度: 480p")
    private val PROFILE_QUALITY_VALUES = listOf("original", "auto", "high", "6mbps", "medium", "low")
    private val PROFILE_QUALITY_LABELS = listOf(
        "画質: 元のまま", "画質: おまかせ(自動計算)", "画質: 高画質(8Mbps)",
        "画質: 6Mbps", "画質: 中画質(4Mbps)", "画質: 低画質(1.5Mbps)"
    )
    private val PROFILE_CODEC_VALUES = listOf("h264", "hevc")
    private val PROFILE_CODEC_LABELS =
        listOf("コーデック: H.264(互換)", "コーデック: HEVC(省容量)")
    private val PROFILE_AUDIO_VALUES = listOf("0", "192", "128", "96")
    private val PROFILE_AUDIO_LABELS =
        listOf("音声: 元のまま", "音声: 192k", "音声: 128k", "音声: 96k")

    /** 1つのフォルダにだけ適用する圧縮設定のダイアログ */
    private fun showFolderProfileDialog(uriString: String) {
        val existing = SettingsStore.getFolderProfile(this, uriString)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            addView(
                TextView(this@SettingsActivity).apply {
                    text = humanReadableFolderPath(Uri.parse(uriString))
                    textSize = 13f
                }
            )
        }

        val resolutionSpinner = addProfileSpinner(
            container, PROFILE_RESOLUTION_LABELS, PROFILE_RESOLUTION_VALUES,
            existing?.resolution ?: "original"
        )
        val qualitySpinner = addProfileSpinner(
            container, PROFILE_QUALITY_LABELS, PROFILE_QUALITY_VALUES,
            existing?.quality ?: "medium"
        )
        val codecSpinner = addProfileSpinner(
            container, PROFILE_CODEC_LABELS, PROFILE_CODEC_VALUES,
            existing?.codec ?: "h264"
        )
        val audioSpinner = addProfileSpinner(
            container, PROFILE_AUDIO_LABELS, PROFILE_AUDIO_VALUES,
            (existing?.audioBitrateKbps ?: 128).toString()
        )
        val muteCheckBox = CheckBox(this).apply {
            text = "音声を付けない（ミュート）"
            isChecked = existing?.removeAudio ?: false
        }
        container.addView(muteCheckBox)

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("フォルダ個別の設定")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                SettingsStore.setFolderProfile(
                    this,
                    uriString,
                    SettingsStore.FolderProfile(
                        resolution = resolutionSpinner.selectedValue(),
                        quality = qualitySpinner.selectedValue(),
                        codec = codecSpinner.selectedValue(),
                        audioBitrateKbps =
                            audioSpinner.selectedValue().toIntOrNull() ?: 128,
                        removeAudio = muteCheckBox.isChecked
                    )
                )
                AutoCompressScheduler.reschedule(this)
                updateAutoFolderList()
                Toast.makeText(this, "個別設定を保存しました", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("全体設定を使う") { _, _ ->
                SettingsStore.setFolderProfile(this, uriString, null)
                AutoCompressScheduler.reschedule(this)
                updateAutoFolderList()
                Toast.makeText(
                    this, "このフォルダは全体設定を使うようにしました", Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun addProfileSpinner(
        parent: LinearLayout,
        labels: List<String>,
        values: List<String>,
        selectedValue: String
    ): Spinner {
        val spinner = Spinner(this)
        spinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        val index = values.indexOf(selectedValue)
        spinner.setSelection(if (index >= 0) index else 0)
        spinner.tag = values
        parent.addView(spinner)
        return spinner
    }

    private fun Spinner.selectedValue(): String {
        val values = tag as? List<String> ?: return ""
        return values.getOrNull(selectedItemPosition) ?: ""
    }

    /** SAFのツリーURIから、ユーザーが読める程度のフォルダパス表示用文字列を組み立てる。 */
    private fun humanReadableFolderPath(uri: Uri): String {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2) {
                val volume = if (parts[0] == "primary") "内部ストレージ" else parts[0]
                val path = parts[1]
                if (path.isBlank()) volume else "$volume/$path"
            } else {
                docId
            }
        } catch (e: Exception) {
            uri.lastPathSegment ?: uri.toString()
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** 「今すぐ一括実行」: 時間帯・充電中・Wi-Fi条件を無視して、選択中フォルダをすぐに1回処理する。 */
    private fun runAutoCompressNow() {
        if (selectedAutoFolderUris.isEmpty()) {
            Toast.makeText(this, "先に対象フォルダを選択してください", Toast.LENGTH_SHORT).show()
            return
        }

        // 未保存の変更（フォルダ・最小サイズなど）も反映した状態で実行できるよう、先に保存する
        persistSettings()

        val notificationGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

        AutoCompressScheduler.runNow(this)

        if (notificationGranted) {
            Toast.makeText(
                this,
                "バックグラウンドで一括実行を開始しました。完了すると通知でお知らせします",
                Toast.LENGTH_LONG
            ).show()
        } else {
            ensureNotificationPermission()
            Toast.makeText(
                this,
                "バックグラウンドで一括実行を開始しました（通知が許可されていないため、完了のお知らせは表示されません）",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showTimePicker(initialMinutes: Int, onPicked: (Int) -> Unit) {
        val initialHour = initialMinutes / 60
        val initialMinute = initialMinutes % 60
        TimePickerDialog(
            this,
            { _, hourOfDay, minute -> onPicked(hourOfDay * 60 + minute) },
            initialHour,
            initialMinute,
            true
        ).show()
    }

    private fun updateTimeButtonLabels() {
        binding.btnAutoStartTime.text = "開始 ${formatMinutes(autoStartMinutes)}"
        binding.btnAutoEndTime.text = "終了 ${formatMinutes(autoEndMinutes)}"
    }

    private fun checkRadioForAutoResolution(value: String) {
        val id = when (value) {
            "1080p" -> R.id.radioAutoRes1080p
            "720p" -> R.id.radioAutoRes720p
            "480p" -> R.id.radioAutoRes480p
            else -> R.id.radioAutoResOriginal
        }
        binding.rgAutoCompressResolution.check(id)
    }

    private fun selectedAutoResolutionValue(): String = when (binding.rgAutoCompressResolution.checkedRadioButtonId) {
        R.id.radioAutoRes1080p -> "1080p"
        R.id.radioAutoRes720p -> "720p"
        R.id.radioAutoRes480p -> "480p"
        else -> "original"
    }

    private fun checkRadioForAutoQuality(value: String) {
        val id = when (value) {
            "high" -> R.id.radioAutoQualityHigh
            "6mbps" -> R.id.radioAutoQuality6Mbps
            "low" -> R.id.radioAutoQualityLow
            "original" -> R.id.radioAutoQualityOriginal
            "auto" -> R.id.radioAutoQualityAuto
            else -> R.id.radioAutoQualityMedium
        }
        binding.rgAutoCompressQuality.check(id)
    }

    private fun selectedAutoQualityValue(): String = when (binding.rgAutoCompressQuality.checkedRadioButtonId) {
        R.id.radioAutoQualityHigh -> "high"
        R.id.radioAutoQuality6Mbps -> "6mbps"
        R.id.radioAutoQualityLow -> "low"
        R.id.radioAutoQualityOriginal -> "original"
        R.id.radioAutoQualityAuto -> "auto"
        else -> "medium"
    }

    private fun checkRadioForAutoImageEdge(maxEdgePx: Int) {
        val id = when (maxEdgePx) {
            0 -> R.id.radioAutoImageEdgeOriginal
            3840 -> R.id.radioAutoImageEdge3840
            2560 -> R.id.radioAutoImageEdge2560
            else -> R.id.radioAutoImageEdge3072
        }
        binding.rgAutoCompressImageEdge.check(id)
    }

    private fun selectedAutoImageEdgeValue(): Int =
        when (binding.rgAutoCompressImageEdge.checkedRadioButtonId) {
            R.id.radioAutoImageEdgeOriginal -> 0
            R.id.radioAutoImageEdge3840 -> 3840
            R.id.radioAutoImageEdge2560 -> 2560
            else -> 3072
        }

    private fun checkRadioForAutoCodec(value: String) {
        val id = if (value == "hevc") R.id.radioAutoCodecHevc else R.id.radioAutoCodecH264
        binding.rgAutoCompressCodec.check(id)
    }

    private fun selectedAutoCodecValue(): String =
        if (binding.rgAutoCompressCodec.checkedRadioButtonId == R.id.radioAutoCodecHevc) {
            "hevc"
        } else {
            "h264"
        }

    private fun checkRadioForAutoAudioBitrate(kbps: Int) {
        val id = when (kbps) {
            192 -> R.id.radioAutoAudio192
            96 -> R.id.radioAutoAudio96
            0 -> R.id.radioAutoAudioOriginal
            else -> R.id.radioAutoAudio128
        }
        binding.rgAutoCompressAudioBitrate.check(id)
    }

    private fun selectedAutoAudioBitrateKbps(): Int =
        when (binding.rgAutoCompressAudioBitrate.checkedRadioButtonId) {
            R.id.radioAutoAudio192 -> 192
            R.id.radioAutoAudio96 -> 96
            R.id.radioAutoAudioOriginal -> 0
            else -> 128
        }

    private fun formatMinutes(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return String.format(java.util.Locale.getDefault(), "%02d:%02d", h, m)
    }

    /** 画面上の入力値をSettingsStoreへ保存し、自動軽量化の定期実行スケジュールを更新する。 */
    private fun persistSettings() {
        val suffix = binding.etCompressedSuffix.text?.toString().orEmpty()
        SettingsStore.setCompressedSuffix(this, suffix)
        SettingsStore.setDeleteOriginalEnabled(this, binding.switchDeleteOriginal.isChecked)
        SettingsStore.setAutoCompressWindow(this, autoStartMinutes, autoEndMinutes)

        SettingsStore.setAutoCompressFolderUris(this, selectedAutoFolderUris)
        SettingsStore.setAutoCompressEnabled(this, binding.switchAutoCompressEnabled.isChecked)
        SettingsStore.setAutoCompressRequireCharging(this, binding.switchAutoCompressRequireCharging.isChecked)
        SettingsStore.setAutoCompressWifiOnly(this, binding.switchAutoCompressWifiOnly.isChecked)
        val minSizeMb = binding.etAutoCompressMinSizeMb.text?.toString()?.trim()?.toIntOrNull() ?: 0
        SettingsStore.setAutoCompressMinSizeMb(this, minSizeMb)
        SettingsStore.setAutoCompressResolution(this, selectedAutoResolutionValue())
        SettingsStore.setAutoCompressQuality(this, selectedAutoQualityValue())
        SettingsStore.setAutoCompressImagesEnabled(this, binding.switchAutoCompressImages.isChecked)
        SettingsStore.setAutoCompressImageMaxEdge(this, selectedAutoImageEdgeValue())
        // コーデック / 音声ビットレート / ミュート
        SettingsStore.setAutoCompressCodec(this, selectedAutoCodecValue())
        SettingsStore.setAutoCompressAudioBitrateKbps(this, selectedAutoAudioBitrateKbps())
        SettingsStore.setAutoCompressRemoveAudio(this, binding.switchAutoCompressRemoveAudio.isChecked)

        // 除外キーワード / 1回あたりの上限本数 / バッテリー残量しきい値
        val excludeKeywords = binding.etAutoCompressExcludeKeywords.text?.toString().orEmpty()
            .split(",", "、", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        SettingsStore.setAutoCompressExcludeKeywords(this, excludeKeywords)
        binding.etAutoCompressMaxPerRun.text?.toString()?.trim()?.toIntOrNull()?.let {
            SettingsStore.setAutoCompressMaxPerRun(this, it)
        }
        binding.etAutoCompressMinBattery.text?.toString()?.trim()?.toIntOrNull()?.let {
            SettingsStore.setAutoCompressMinBatteryPercent(this, it)
        }

        AutoCompressScheduler.reschedule(this)
    }
}
