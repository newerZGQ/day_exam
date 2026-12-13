package com.gorden.dayexam.ui.paper

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.Toast
import android.view.WindowManager
import android.view.View.MeasureSpec
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.gorden.dayexam.R
import com.gorden.dayexam.databinding.FragmentPaperListLayoutBinding
import com.gorden.dayexam.db.entity.PaperInfo
import com.gorden.dayexam.parser.AiPaperParser
import com.gorden.dayexam.parser.FormatedPaperParser
import com.gorden.dayexam.repository.DataRepository
import com.gorden.dayexam.repository.AiNetworkException
import com.gorden.dayexam.repository.AiResponseParseException
import com.gorden.dayexam.parser.extract.UnsupportedDocumentFormatException
import com.gorden.dayexam.parser.extract.DocumentExtractionException
import com.gorden.dayexam.ui.dialog.EditTextDialog
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.gorden.dayexam.repository.AiNoApiKeyException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.lang.Exception
import java.util.Locale

class PaperListFragment : Fragment() {
    companion object {
        private const val TAG = "PaperImport"

        /** 复制所选文件的最长等待时间。云盘/网络文件 provider 可能长时间不返回。 */
        private const val COPY_TIMEOUT_MS = 2 * 60 * 1000L

        /** 一次 AI 解析的最长等待时间，避免 Agent 卡住时弹窗无限转圈。 */
        private const val AI_IMPORT_TIMEOUT_MS = 15 * 60 * 1000L
    }

    private var _binding: FragmentPaperListLayoutBinding? = null
    private val binding get() = _binding!!

    private val paperListViewModel: PaperListViewModel by lazy {
        ViewModelProvider(this).get(PaperListViewModel::class.java)
    }
    private lateinit var adapter: PaperListAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var isInEditMode: Boolean = false
    private var currentPaperInfo: PaperInfo? = null

    // 导入原始文档 - 使用AI解析
    private val rawDocumentPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                importFirstPickedFile(result.data) { uri -> importRawDocumentFromUri(uri) }
            }
        }

    // 导入格式化文档 - 使用模版
    private val formattedDocumentPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                importFirstPickedFile(result.data) { uri -> importFormattedDocumentFromUri(uri) }
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPaperListLayoutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        initPaperList()
        initData()
    }

    @SuppressLint("SetTextI18n")
    private fun initPaperList() {
        adapter = PaperListAdapter(object : PaperListAdapter.Listener {
            override fun onItemClicked(paperInfo: PaperInfo) {
                if (isInEditMode) {
                    exitEditMode()
                    return
                }
                // 记录当前选中的 paperInfo
                currentPaperInfo = paperInfo
                // 通知适配器更新以显示绿色标题
                adapter.setData(adapter.getPapers(), paperInfo.id)
                // 通过 EventBus 发送事件
                DataRepository.updateCurPaperId(paperInfo.id)
            }

            override fun onItemLongPressed(holder: PaperViewHolder, paperInfo: PaperInfo) {
                enterEditMode()
                // 进入编辑模式，并开始拖拽
                binding.root.post {
                    itemTouchHelper.startDrag(holder)
                }
            }

            override fun onItemDeleteClicked(paperInfo: PaperInfo) {
                deletePaper(paperInfo)
            }
        })

        binding.paperList.adapter = adapter
        binding.paperList.layoutManager = LinearLayoutManager(this.context)

        // 启用拖拽排序
        val dragCallback = DragCallback().apply {
            listener = object : DragCallback.OnItemTouchListener {
                override fun onMove(fromPosition: Int, toPosition: Int) {
                    adapter.onItemMove(fromPosition, toPosition)
                }

                override fun clearView() {
                    // 拖拽结束后，持久化新的排序
                    val papers = adapter.getPapers()
                    viewLifecycleOwner.lifecycleScope.launch {
                        paperListViewModel.updatePaperOrder(papers)
                    }
                }
            }
        }
        itemTouchHelper = ItemTouchHelper(dragCallback)
        itemTouchHelper.attachToRecyclerView(binding.paperList)

        // 顶部布局里的 addPaper 按钮，普通模式：打开文件选择器；编辑模式：退出编辑模式
        binding.addPaper.setOnClickListener {
            Log.d("PaperListFragment", "click add")
            if (isInEditMode) {
                exitEditMode()
            } else {
                showImportPaperDialog()
            }
        }

    }


    private fun initData() {
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                currentPaperInfo = DataRepository.getCurPaperInfo()
            }
            // 试卷列表
            withContext(Dispatchers.Main) {
                paperListViewModel.getAllPapers().observe(viewLifecycleOwner) {
                    adapter.setData(it, currentPaperInfo?.id ?: -1)
                }
            }
            currentPaperInfo?.let {
                DataRepository.updateCurPaperId(it.id)
            }
        }
    }

    private var loadingDialog: androidx.appcompat.app.AlertDialog? = null
    private var shouldClearScreenOn = false
    private var loadingMessageResId: Int = 0
    private var loadingDone: Int = -1
    private var loadingTotal: Int = -1
    private var loadingStartedAt: Long = 0L
    private var loadingTicker: Job? = null

    /**
     * 文件选择器可能把结果放在 data 里，也可能只放在 clipData 里
     * （多选模式或部分第三方文件管理器）。这里统一处理，绝不静默丢掉用户的选择。
     */
    private fun importFirstPickedFile(intent: Intent?, onPicked: (Uri) -> Unit) {
        val uris = LinkedHashSet<Uri>()
        intent?.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index)?.uri?.let(uris::add)
            }
        }
        intent?.data?.let(uris::add)

        val firstUri = uris.firstOrNull()
        if (firstUri == null) {
            Log.e(TAG, "file picker returned no uri, intent=$intent")
            val ctx = context ?: return
            Toast.makeText(ctx, R.string.import_no_file_selected, Toast.LENGTH_LONG).show()
            return
        }
        if (uris.size > 1) {
            Log.w(TAG, "multiple files picked (${uris.size}), only the first one is imported")
            val ctx = context ?: return
            Toast.makeText(ctx, R.string.import_only_first_file, Toast.LENGTH_LONG).show()
        }
        onPicked(firstUri)
    }

    private fun showLoadingDialog(messageResId: Int) {
        val context = context ?: return
        val activity = activity ?: return

        // Screen On Logic
        val window = activity.window
        val flags = window.attributes.flags
        if ((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            shouldClearScreenOn = true
        } else {
            shouldClearScreenOn = false
        }

        loadingMessageResId = messageResId
        loadingDone = -1
        loadingTotal = -1
        loadingStartedAt = SystemClock.elapsedRealtime()

        if (loadingDialog == null) {
            val builder = AlertDialog.Builder(context)
            val view = LayoutInflater.from(context).inflate(R.layout.dialog_loading, null)
            view.findViewById<TextView>(R.id.message).setText(messageResId)
            builder.setView(view)
            builder.setCancelable(false) // Prevent user from dismissing
            loadingDialog = builder.create()
        }

        renderLoadingMessage()
        loadingDialog?.show()
        startLoadingTicker()
    }

    /** 每秒钟刷新一次等待时长，模型很慢时用户也能看到界面仍然在动。 */
    private fun startLoadingTicker() {
        loadingTicker?.cancel()
        loadingTicker = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                renderLoadingMessage()
                delay(1_000)
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun renderLoadingMessage() {
        val ctx = context ?: return
        val messageView = loadingDialog?.findViewById<TextView>(R.id.message) ?: return
        val base = if (loadingMessageResId != 0) ctx.getString(loadingMessageResId) else ""
        val progress =
            if (loadingTotal > 0) " (${loadingDone.coerceAtLeast(0)}/$loadingTotal)" else ""
        val elapsedSeconds =
            if (loadingStartedAt > 0L) {
                (SystemClock.elapsedRealtime() - loadingStartedAt) / 1000L
            } else {
                0L
            }
        val elapsed = String.format(Locale.US, " · %02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60)
        messageView.text = "$base$progress$elapsed"
    }

    private fun setLoadingMessage(messageResId: Int) {
        loadingMessageResId = messageResId
        loadingDone = -1
        loadingTotal = -1
        renderLoadingMessage()
    }

    private fun dismissLoadingDialog() {
        loadingTicker?.cancel()
        loadingTicker = null
        loadingStartedAt = 0L
        loadingDialog?.dismiss()
        val activity = activity ?: return
        if (shouldClearScreenOn) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            shouldClearScreenOn = false
        }
    }

    private fun updateLoadingMessage(done: Int, total: Int) {
        loadingDone = done
        loadingTotal = total
        renderLoadingMessage()
    }

    private fun showImportErrorDialog(message: String) {
        if (!isAdded) {
            Log.e(TAG, "import error while fragment detached: $message")
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.import_failed_title)
            .setMessage(message)
            .setPositiveButton(R.string.dialog_confirm, null)
            .show()
    }

    private fun enterEditMode() {
        if (isInEditMode) return
        isInEditMode = true
        adapter.setEditMode(true)
        binding.addPaper.animate()
            .rotation(45f)
            .setDuration(200)
            .start()
    }

    private fun exitEditMode() {
        if (!isInEditMode) return
        isInEditMode = false
        adapter.setEditMode(false)
        binding.addPaper.animate()
            .rotation(0f)
            .setDuration(200)
            .start()
    }

    override fun onDestroyView() {
        dismissLoadingDialog()
        super.onDestroyView()
        _binding = null
    }

    private fun showImportPaperDialog() {
        val ctx = context ?: return
        val bottomSheetDialog = BottomSheetDialog(ctx)
        val view = layoutInflater.inflate(R.layout.dialog_import_paper_bottom_sheet, null)
        bottomSheetDialog.setContentView(view)

        // 导入原始文档 - 使用AI解析
        view.findViewById<View>(R.id.import_raw_document).setOnClickListener {
            bottomSheetDialog.dismiss()
            openFileBrowser(rawDocumentPickerLauncher)
        }

        // 导入格式化文档 - 使用模版
        view.findViewById<View>(R.id.import_formatted_document).setOnClickListener {
            bottomSheetDialog.dismiss()
            openFileBrowser(formattedDocumentPickerLauncher)
        }

        bottomSheetDialog.show()
    }

    private fun deletePaper(paperInfo: PaperInfo) {
        val ctx = context ?: return
        EditTextDialog(
            ctx,
            ctx.resources.getString(R.string.dialog_delete_paper_title),
            ctx.getString(R.string.dialog_delete_paper_message, paperInfo.title),
            editCallBack = object : EditTextDialog.EditCallBack {
                override fun onConfirmContent(
                    dialog: EditTextDialog,
                    content: String,
                    subContent: String
                ) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val success = paperListViewModel.deletePaper(paperInfo)
                        if (success && currentPaperInfo?.id == paperInfo.id) {
                            DataRepository.updateCurPaperId(-1)
                            currentPaperInfo = null
                        }
                        val ctxInner = context ?: return@launch
                        Toast.makeText(
                            ctxInner,
                            ctxInner.getString(
                                if (success) R.string.toast_delete_paper_success
                                else R.string.toast_delete_paper_failed
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        ).show()
    }

    private fun openFileBrowser(launcher: ActivityResultLauncher<Intent>) {
        val intent = Intent(Intent.ACTION_GET_CONTENT)
        intent.type = "*/*"
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        launcher.launch(intent)
    }

    /**
     * 把文件选择器返回的 Uri 拷贝到应用私有目录。
     * 任何一步失败都会抛出 [ImportFileException]，由调用方展示给用户，绝不静默返回。
     */
    private suspend fun copyPickedFileToImportDir(uri: Uri): File {
        try {
            val copied = withTimeoutOrNull(COPY_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val context = requireContext()
                    val fileName =
                        resolveImportFileName(uri)
                            .let { File(it).name }
                            .ifBlank { "paper_${System.currentTimeMillis()}" }
                    val destDir = File(context.filesDir, "imported_papers")
                    if (!destDir.exists() && !destDir.mkdirs()) {
                        throw ImportFileException(context.getString(R.string.import_copy_failed))
                    }
                    val destFile = File(destDir, fileName)
                    val input =
                        try {
                            context.contentResolver.openInputStream(uri)
                        } catch (e: Exception) {
                            Log.e(TAG, "openInputStream failed for $uri", e)
                            null
                        } ?: throw ImportFileException(context.getString(R.string.import_read_failed))
                    input.use { source ->
                        FileOutputStream(destFile).use { target -> source.copyTo(target) }
                    }
                    if (!destFile.exists() || destFile.length() <= 0L) {
                        throw ImportFileException(context.getString(R.string.import_empty_file))
                    }
                    destFile
                }
            }
            if (copied == null) {
                throw ImportFileException(requireContext().getString(R.string.import_read_timeout))
            }
            return copied
        } catch (e: ImportFileException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "copy picked file failed uri=$uri", e)
            throw ImportFileException(
                requireContext().getString(R.string.import_copy_failed) + ": " + (e.message ?: "")
            )
        }
    }

    /**
     * 导入原始文档 - 使用AI解析试题
     */
    private fun importRawDocumentFromUri(uri: Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                showLoadingDialog(R.string.import_reading_file)
                val destFile = copyPickedFileToImportDir(uri)
                val fileName = destFile.name
                Log.d(TAG, "raw import start file=$fileName size=${destFile.length()}")

                if (withContext(Dispatchers.IO) { AiPaperParser.checkExist(destFile.absolutePath) }) {
                    Log.d(TAG, "raw import skipped: paper already exists")
                    Toast.makeText(
                        requireContext(),
                        R.string.toast_paper_already_exists,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                setLoadingMessage(R.string.parsing_ai_please_wait)
                val result = withTimeoutOrNull(AI_IMPORT_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        AiPaperParser.parseFromFile(
                            destFile.absolutePath,
                            progressCallback = { done, total ->
                                withContext(Dispatchers.Main) {
                                    updateLoadingMessage(done, total)
                                }
                            }
                        )
                    }
                }

                when {
                    result == null -> {
                        Log.e(TAG, "raw import timed out file=$fileName")
                        showImportErrorDialog(getString(R.string.ai_parse_timeout))
                    }
                    result.isSuccess -> {
                        Log.d(TAG, "raw import success file=$fileName")
                        Toast.makeText(
                            requireContext(),
                            R.string.ai_parse_success,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    else -> {
                        val error =
                            result.exceptionOrNull() ?: RuntimeException("unknown AI parse error")
                        Log.e(TAG, "raw import failed file=$fileName", error)
                        showAiErrorDialog(error)
                    }
                }
            } catch (e: ImportFileException) {
                Log.e(TAG, "raw import file error", e)
                showImportErrorDialog(e.message ?: getString(R.string.import_failed_generic))
            } catch (e: Exception) {
                Log.e(TAG, "raw import crashed", e)
                showAiErrorDialog(e)
            } finally {
                dismissLoadingDialog()
            }
        }
    }

    /**
     * 导入格式化文档 - 使用模版格式解析
     */
    private fun importFormattedDocumentFromUri(uri: Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                showLoadingDialog(R.string.import_reading_file)
                val destFile = copyPickedFileToImportDir(uri)
                val fileName = destFile.name
                Log.d(TAG, "formatted import start file=$fileName size=${destFile.length()}")

                if (withContext(Dispatchers.IO) {
                        FormatedPaperParser.checkExist(destFile.absolutePath)
                    }
                ) {
                    Log.d(TAG, "formatted import skipped: paper already exists")
                    Toast.makeText(
                        requireContext(),
                        R.string.toast_paper_already_exists,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                setLoadingMessage(R.string.parsing_formatted_please_wait)
                val questionCount = withContext(Dispatchers.IO) {
                    FormatedPaperParser.parseFromFile(destFile.absolutePath)
                }
                Log.d(TAG, "formatted import success file=$fileName questions=$questionCount")
                Toast.makeText(
                    requireContext(),
                    getString(R.string.formatted_parse_success, questionCount),
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: ImportFileException) {
                Log.e(TAG, "formatted import file error", e)
                showImportErrorDialog(e.message ?: getString(R.string.import_failed_generic))
            } catch (e: Exception) {
                Log.e(TAG, "formatted import crashed", e)
                showImportErrorDialog(e.message ?: getString(R.string.import_failed_generic))
            } finally {
                dismissLoadingDialog()
            }
        }
    }

    /**
     * 通过 ContentResolver 查询 Uri 对应的文件名
     */
    private fun queryDisplayName(uri: Uri): String? {
        val context = context ?: return null
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index != -1 && it.moveToFirst()) {
                return it.getString(index)
            }
        }
        return null
    }

    private fun resolveImportFileName(uri: Uri): String {
        val displayName = queryDisplayName(uri)
        if (!displayName.isNullOrBlank()) {
            return displayName
        }

        val context = context
        val mimeType = context?.contentResolver?.getType(uri)
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
            ?: uri.lastPathSegment
                ?.substringAfterLast('.', "")
                ?.takeIf { it.isNotBlank() }
        val normalizedExtension = extension?.trimStart('.')
        val resolved = if (normalizedExtension.isNullOrBlank()) {
            "paper_${System.currentTimeMillis()}"
        } else {
            "paper_${System.currentTimeMillis()}.$normalizedExtension"
        }
        return resolved
    }

    private fun showAiErrorDialog(e: Throwable) {
        if (!isAdded) {
            Log.e(TAG, "AI import error while fragment detached", e)
            return
        }
        val context = requireContext()
        val userMessage = when (e) {
            is AiNetworkException -> context.getString(R.string.error_ai_network, e.message)
            is AiResponseParseException -> context.getString(R.string.error_ai_response_parse, e.message)
            is AiNoApiKeyException -> e.message ?: context.getString(R.string.ai_api_key_missing)
            else -> {
                if (e.message?.startsWith(context.getString(R.string.ai_parse_failed_prefix)) == true) {
                    e.message
                } else {
                    context.getString(R.string.ai_parse_failed_prefix) + e.message
                }
            }
        } ?: "Unknown Error"

        // 不支持的格式是用户可理解的选择错误，不需要把整段堆栈甩给用户
        val fullErrorMessage =
            if (e is UnsupportedDocumentFormatException || e is DocumentExtractionException) {
                userMessage
            } else {
                "$userMessage\n\n${context.getString(R.string.ai_parse_template_hint)}\n\n${e.stackTraceToString()}"
            }

        // Custom ScrollView with max height (50% of screen height)
        val scrollView = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (resources.displayMetrics.heightPixels * 0.5).toInt()
                val heightSpec = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, heightSpec)
            }
        }

        val padding = (24 * resources.displayMetrics.density).toInt()
        val textView = TextView(context).apply {
            text = fullErrorMessage
            setPadding(padding, padding / 2, padding, 0)
            setTextIsSelectable(true)
            textSize = 13f
        }

        scrollView.addView(textView)

        AlertDialog.Builder(context)
            .setTitle(R.string.ai_error_dialog_title)
            .setView(scrollView)
            .setPositiveButton(R.string.dialog_confirm, null)
            .setNeutralButton(R.string.action_copy) { _, _ ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("Error Info", fullErrorMessage)
                clipboard.setPrimaryClip(clip)
                Toast.makeText(context, R.string.toast_copy_success, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

}

/** 导入文件准备阶段（读取/复制）的用户可见错误，不展示堆栈。 */
private class ImportFileException(message: String) : Exception(message)
