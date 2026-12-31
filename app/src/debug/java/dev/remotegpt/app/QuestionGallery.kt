package dev.remotegpt.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import kotlinx.serialization.json.*

/** Local fixtures only. Sending an answer updates the sample card in memory. */
@Composable internal fun QuestionGallery(multiple: Boolean) {
    val request = remember(multiple) { sampleQuestionRequest(multiple) }
    var submitted by remember(multiple) { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var editingQuestion by remember { mutableStateOf(false) }
    val prompt = remember {
        TimelineItem("prompt", "guide", "userMessage", "帮我把项目文档整理成一份入门指南。", true)
    }
    GlassWorkbenchScaffold(topBar = {
        WorkbenchHeader("整理项目文档", ConnectionStatus.ONLINE, true, {}, onMenu = {})
    }) { padding ->
        ConversationViewport(Modifier.padding(padding).consumeWindowInsets(padding), dock = {
            if (editingQuestion) QuestionInputDock(running = false, stopping = false, online = true, onStop = {})
            else MessageComposer(Draft(text = draft), listOf("sample" to "GPT-5.4"), "sample", true, false,
                onText = { draft = it }, onRemoveAttachment = {}, onModel = {},
                onImage = {}, onFile = {}, onCamera = {}, onSend = { draft = "" }, effort = "high")
        }) { listPadding, _ ->
            LazyColumn(
                Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize().workbenchBackdropSource(),
                contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { TimelineCard(prompt, {}) }
                item(key = request.key) {
                    UserQuestionsCard(PendingQuestions(request, submitted), onEditing = { editingQuestion = it }) {
                        submitted = true
                    }
                }
            }
        }
    }
}

private fun sampleQuestionRequest(multiple: Boolean): ServerRequest {
    val questions = buildList {
        add(UserQuestion("audience", "这份指南主要写给谁？", "目标读者", listOf(
            UserQuestionOption("新成员（推荐）", "从安装环境讲到第一次运行项目。"),
            UserQuestionOption("项目维护者", "重点介绍目录结构、调试和测试。"),
            UserQuestionOption("两类读者", "分为快速入门和进阶维护两部分。"),
        ), isOther = true))
        if (multiple) {
            add(UserQuestion("location", "指南放在哪里？", "文档位置", listOf(
                UserQuestionOption("项目首页", "在 README 中直接展示完整指南。"),
                UserQuestionOption("独立文档", "在 README 中保留简短介绍和链接。"),
            )))
            add(UserQuestion("example", "想用什么例子演示项目的主要功能？", "示例"))
        }
    }
    return ServerRequest("preview", JsonPrimitive(if (multiple) 2 else 1), "item/tool/requestUserInput", buildJsonObject {
        put("threadId", "guide-preview")
        put("turnId", "guide")
        put("itemId", "guide-questions")
        put("isBlocking", multiple)
        put("questions", wireJson.encodeToJsonElement(questions))
    })
}
