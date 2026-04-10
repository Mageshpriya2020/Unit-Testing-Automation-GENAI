package com.advanced.unittestgenerator.services

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*

@Service(Service.Level.PROJECT)
class TestGenerationService(private val project: Project) {

    private val aiService = project.service<AIService>()
    private val qualityAnalyzer = project.service<TestQualityAnalyzer>()

    private val aiFieldRegex = Regex("(?s)(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:private|public|protected|static|final|\\s)+[a-zA-Z0-9_$.<>\\[\\]]+\\s+([a-zA-Z0-9_]+)\\s*;")
    private val aiMethodRegex = Regex("(?s)(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:public\\s+|private\\s+|protected\\s+|static\\s+|final\\s+)*(?!new\\s)(?:[a-zA-Z0-9_$.<>\\[\\]]+\\s+)([a-zA-Z0-9_]+)\\s*\\(([^)]*)\\)\\s*(?:throws\\s+[a-zA-Z0-9_\\s,]+)?\\s*\\{")

    /**
     * Entry point for class-level generation with a progress bar.
     * Makes a single AI call per method — no self-correction retries.
     */
    fun generateTestsForClass(psiClass: PsiClass, sourceFile: PsiFile) {
        val methods = psiClass.methods.filter { !it.isConstructor }
        if (methods.isEmpty()) return

        com.intellij.openapi.progress.ProgressManager.getInstance().run(object : com.intellij.openapi.progress.Task.Backgroundable(project, "Generating Smart Tests for ${psiClass.name}", true) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                indicator.isIndeterminate = false

                var totalInputTokens = 0
                var totalOutputTokens = 0

                for ((index, method) in methods.withIndex()) {
                    if (indicator.isCanceled) break

                    indicator.fraction = index.toDouble() / methods.size.toDouble()
                    indicator.text = "[${index + 1}/${methods.size}] Generating: ${method.name}"

                    val (generatedMethodName, usage, _) = generateTestForMethodWithUsage(method, psiClass, sourceFile)

                    if (usage != null) {
                        totalInputTokens += usage.promptTokens
                        totalOutputTokens += usage.completionTokens
                    }

                    if (generatedMethodName != null) {
                        ApplicationManager.getApplication().invokeLater {
                            NotificationGroupManager.getInstance()
                                .getNotificationGroup("Advanced Unit Test Generator")
                                ?.createNotification(
                                    "Test Generated",
                                    "<html>Test for <b>'${method.name}'</b> generated successfully.</html>",
                                    NotificationType.INFORMATION
                                )?.notify(project)
                        }
                    }

                    indicator.fraction = (index + 1).toDouble() / methods.size.toDouble()
                    Thread.sleep(500)
                }

                // ── Token / Usage Summary ──
                if (!indicator.isCanceled) {
                    ApplicationManager.getApplication().invokeLater {
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("Advanced Unit Test Generator")
                            ?.createNotification(
                                "Token Usage Summary – Class Level",
                                "<html>" +
                                        "<b>Selection:</b> Class &mdash; <b>${psiClass.name}</b> (${methods.size} method(s))<br/><br/>" +
                                        "<b>Input Tokens:</b> $totalInputTokens<br/>" +
                                        "<b>Output Tokens:</b> $totalOutputTokens<br/>" +
                                        "<b>Total Tokens:</b> ${totalInputTokens + totalOutputTokens}<br/><br/>" +
                                        "<b>Avg Input Tokens / Method:</b> ${if (methods.isNotEmpty()) totalInputTokens / methods.size else 0}<br/>" +
                                        "<b>Avg Output Tokens / Method:</b> ${if (methods.isNotEmpty()) totalOutputTokens / methods.size else 0}" +
                                        "</html>",
                                NotificationType.INFORMATION
                            )?.notify(project)
                    }
                }
            }
        })
    }

    // Holds the PSI analysis result with proper types — avoids unchecked List<Any> casts
    private data class MethodAnalysis(
        val sourceCode: String,
        val fields: List<String>,
        val sourceImports: List<String>,
        val helperMethods: String
    )

    /**
     * Makes a single AI call for the given method.
     * Returns Triple(generatedMethodName, tokenUsage, unused pair).
     */
    private fun generateTestForMethodWithUsage(
        method: PsiMethod,
        containingClass: PsiClass,
        sourceFile: PsiFile
    ): Triple<String?, TokenUsage?, Pair<Int, Int>> {
        val rootDir = getOrCreateTestDirectory(sourceFile) ?: return Triple(null, null, 0 to 0)

        // PSI access must be wrapped in runReadAction when on a background thread
        val analysis = com.intellij.openapi.application.ReadAction.compute<MethodAnalysis, RuntimeException> {
            val code = method.text
            val sourceFields = mutableListOf<String>()
            val imports = (sourceFile as? PsiJavaFile)?.importList?.allImportStatements?.map { it.text } ?: emptyList<String>()
            val contextualMappings = mutableListOf<String>()
            val classDefinitions = mutableMapOf<String, String>()

            fun extractDeepClassDefinitions(type: PsiType?) {
                if (type == null) return
                if (type is PsiClassType) {
                    val resolvedClass = type.resolve()
                    if (resolvedClass != null) {
                        val qName = resolvedClass.qualifiedName
                        if (qName != null && !qName.startsWith("java.") && !qName.startsWith("org.springframework.")) {
                            if (!classDefinitions.containsKey(qName)) {
                                val fieldsString = resolvedClass.fields.joinToString(", ") { "${it.type.presentableText} ${it.name}" }

                                // Detect private builder and public constructor
                                val builderMethod = resolvedClass.findMethodsByName("builder", false)
                                    .firstOrNull { it.hasModifierProperty(PsiModifier.STATIC) }
                                val builderVisibility = when {
                                    builderMethod == null -> "ABSENT"
                                    builderMethod.hasModifierProperty(PsiModifier.PUBLIC) -> "PUBLIC"
                                    builderMethod.hasModifierProperty(PsiModifier.PRIVATE) -> "PRIVATE"
                                    else -> "DEFAULT/PROTECTED"
                                }

                                val hasPublicNoArgConstructor = resolvedClass.constructors.isEmpty() ||
                                        resolvedClass.constructors.any { it.parameterList.parametersCount == 0 && it.hasModifierProperty(PsiModifier.PUBLIC) }

                                val visibilityInfo = "Builder: $builderVisibility, No-Arg Constructor: ${if (hasPublicNoArgConstructor) "PUBLIC" else "PRIVATE/ABSENT"}"

                                if (fieldsString.isNotEmpty()) {
                                    classDefinitions[qName] = "Class ${resolvedClass.name} ($visibilityInfo) has fields: [$fieldsString]"
                                }

                                if (builderVisibility == "PRIVATE" && hasPublicNoArgConstructor) {
                                    sourceFields.add("HINT: Class ${resolvedClass.name} has a PRIVATE builder() method. Use 'new ${resolvedClass.name}()' and setter methods instead of the builder pattern in Arrange section.")
                                } else if (builderVisibility == "ABSENT" && !hasPublicNoArgConstructor) {
                                    sourceFields.add("HINT: Class ${resolvedClass.name} has no builder and no public no-arg constructor. Use available public constructors or factory methods if visible.")
                                }

                                contextualMappings.add("${type.presentableText} -> $qName")
                            }
                        }
                    }
                    // Recursively extract from generic parameters (e.g., List<CSRProjectDTO>)
                    type.parameters.forEach { extractDeepClassDefinitions(it) }
                } else if (type is PsiArrayType) {
                    extractDeepClassDefinitions(type.componentType)
                } else if (type is PsiWildcardType) {
                    extractDeepClassDefinitions(type.bound)
                }
            }

            val helpers = mutableMapOf<String, String>()
            val visitedMethods = mutableSetOf<PsiMethod>(method)
            val queue = mutableListOf<PsiMethod>(method)

            while (queue.isNotEmpty()) {
                val current = queue.removeAt(0)
                current.accept(object : com.intellij.psi.JavaRecursiveElementVisitor() {
                    override fun visitMethodCallExpression(expression: com.intellij.psi.PsiMethodCallExpression) {
                        super.visitMethodCallExpression(expression)
                        extractDeepClassDefinitions(expression.type)
                        val resolved = expression.resolveMethod()
                        if (resolved != null) {
                            if (resolved.containingClass == containingClass && !visitedMethods.contains(resolved)) {
                                visitedMethods.add(resolved)
                                helpers[resolved.name] = resolved.text
                                queue.add(resolved)
                            }
                        }
                    }

                    override fun visitLocalVariable(variable: PsiLocalVariable) {
                        super.visitLocalVariable(variable)
                        extractDeepClassDefinitions(variable.type)
                    }

                    override fun visitNewExpression(expression: PsiNewExpression) {
                        super.visitNewExpression(expression)
                        extractDeepClassDefinitions(expression.type)
                    }

                    override fun visitTypeCastExpression(expression: PsiTypeCastExpression) {
                        super.visitTypeCastExpression(expression)
                        extractDeepClassDefinitions(expression.type)
                    }
                })
            }

            val helperCode = helpers.values.joinToString("\n\n")

            // Extract return type context
            extractDeepClassDefinitions(method.returnType)

            // Extract parameter context
            method.parameterList.parameters.forEach { param ->
                extractDeepClassDefinitions(param.type)
            }

            containingClass.fields.forEach { field ->
                val type = field.type
                val isPrimitive = type is PsiPrimitiveType || type.canonicalText == "java.lang.String" || type.canonicalText.startsWith("java.lang.")

                // ← ADD THIS: treat Logger as non-mockable like primitives
                val isLogger = type.canonicalText == "org.slf4j.Logger" ||
                        type.canonicalText == "java.util.logging.Logger" ||
                        type.canonicalText.endsWith(".Logger")

                val fieldTag = if (isPrimitive) "FIELD: (NON-MOCKABLE) " else "FIELD: (OBJECT) "

                sourceFields.add("$fieldTag${type.presentableText} ${field.name}")

                if (field.hasAnnotation("org.springframework.beans.factory.annotation.Value")) {
                    sourceFields.add("HINT: Field '${field.name}' has @Value. Use ReflectionTestUtils.setField(target, \"${field.name}\", value) in tests.")
                } else if (isPrimitive) {
                    sourceFields.add("HINT: Field '${field.name}' is primitive/String. Do NOT mock. Set it directly or via ReflectionTestUtils.")
                }
            }

            contextualMappings.distinct().forEach { sourceFields.add("CONTEXT: $it") }
            classDefinitions.values.forEach { sourceFields.add("DTO_DEF: $it") }

            MethodAnalysis(code, sourceFields, imports, helperCode)
        }

        val testClassName = com.intellij.openapi.application.ReadAction.compute<String, RuntimeException> {
            containingClass.name ?: "UnknownClass"
        }
        val testFileName = "${testClassName}Test.java"
        val packageName = com.intellij.openapi.application.ReadAction.compute<String, RuntimeException> {
            (sourceFile as? PsiClassOwner)?.packageName ?: ""
        }

        val testFile = rootDir.findChild(testFileName)
        val existingMethods = if (testFile != null) {
            val currentText = com.intellij.openapi.application.ReadAction.compute<String, RuntimeException> {
                String(testFile.contentsToByteArray())
            }
            aiMethodRegex.findAll(currentText).map {
                extractSignature(it.groupValues[1], it.groupValues[2])
            }.toList()
        } else emptyList()

        // ✅ Signature-based cleanup: remove old tests for this method
        if (testFile != null) {
            ApplicationManager.getApplication().invokeAndWait {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    val psiManager = PsiManager.getInstance(project)
                    val psiTestFile = psiManager.findFile(testFile) as? PsiJavaFile
                    val psiTestClass = psiTestFile?.classes?.firstOrNull()
                    if (psiTestClass != null) {
                        val sourceMethodNameLower = method.name.lowercase()
                        val oldTests = psiTestClass.methods.filter { testMethod ->
                            val isTestMethod = testMethod.annotations.any { annot ->
                                val qName = annot.qualifiedName ?: ""
                                qName.contains("Test") || qName.contains("ParameterizedTest") || qName.contains("RepeatedTest")
                            }
                            isTestMethod && testMethod.name.lowercase().contains(sourceMethodNameLower)
                        }
                        oldTests.forEach { it.delete() }
                    }
                }
                // ✅ Optimized: Only commit and save the specific test file
                PsiDocumentManager.getInstance(project).commitAllDocuments()
                val docManager = FileDocumentManager.getInstance()
                docManager.getDocument(testFile)?.let { docManager.saveDocument(it) }
            }
        }

        val aiResponse = aiService.generateTestForCode(
            analysis.sourceCode, analysis.fields, testClassName, packageName,
            testFile != null, existingMethods, analysis.sourceImports, analysis.helperMethods
        )
        val generatedCode = aiResponse.content
        val usage = aiResponse.usage

        val latch = java.util.concurrent.CountDownLatch(1)
        var generatedMethodName: String? = null

        ApplicationManager.getApplication().invokeLater {
            try {
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    var targetFile = testFile
                    if (targetFile != null) {
                        val currentText = String(targetFile.contentsToByteArray())
                        val mergedText = sanitizeAndMerge(currentText, generatedCode, testClassName, analysis.sourceImports)
                        targetFile.setBinaryContent(mergedText.toByteArray())
                    } else {
                        targetFile = rootDir.createChildData(this@TestGenerationService, testFileName)
                        val initialContent = buildString {
                            if (packageName.isNotEmpty()) append("package $packageName;\n\n")
                            append("import org.junit.jupiter.api.Test;\n")
                            append("import org.junit.jupiter.api.extension.ExtendWith;\n")
                            append("import org.mockito.InjectMocks;\n")
                            append("import org.mockito.Mock;\n")
                            append("import org.mockito.junit.jupiter.MockitoExtension;\n")
                            append("import static org.junit.jupiter.api.Assertions.*;\n")
                            append("import static org.mockito.Mockito.*;\n")
                            append("import static org.assertj.core.api.Assertions.*;\n\n")
                            append("@ExtendWith(MockitoExtension.class)\n")
                            append("class ${testClassName}Test {\n\n")
                            com.intellij.openapi.application.ReadAction.run<RuntimeException> {
                                containingClass.fields.forEach { field ->
                                    val type = field.type
                                    val isMockable = type !is PsiPrimitiveType &&
                                            type.canonicalText != "java.lang.String" &&
                                            !type.canonicalText.startsWith("java.lang.")

                                    if (isMockable) {
                                        append("    @Mock\n    private ${type.presentableText} ${field.name};\n\n")
                                    } else {
                                        append("    private ${type.presentableText} ${field.name};\n\n")
                                    }
                                }
                            }
                            append("    @InjectMocks\n    private $testClassName ${testClassName.replaceFirstChar { it.lowercase() }};\n\n")
                            append("}\n")
                        }
                        val mergedText = sanitizeAndMerge(initialContent, generatedCode, testClassName, analysis.sourceImports)
                        targetFile.setBinaryContent(mergedText.toByteArray())
                    }

                    // ✅ Optimized: Only commit documents and save the specific test file
                    PsiDocumentManager.getInstance(project).commitAllDocuments()
                    val docManager = FileDocumentManager.getInstance()
                    docManager.getDocument(targetFile)?.let { docManager.saveDocument(it) }

                    PsiManager.getInstance(project).findFile(targetFile)?.let { psiFile ->
                        DaemonCodeAnalyzer.getInstance(project).restart(psiFile)
                    }

                    // Extract the generated method name
                    val methodRegex = Regex("void\\s+([a-zA-Z0-9_]+)\\s*\\(")
                    generatedMethodName = methodRegex.find(generatedCode)?.groupValues?.get(1)
                }
            } finally {
                latch.countDown()
            }
        }

        val timedOut = !latch.await(45, java.util.concurrent.TimeUnit.SECONDS)
        if (timedOut) {
            showErrorNotification("Generation Timeout", "The test generation for '$testClassName' timed out while writing to disk.")
        }

        if (generatedMethodName == null && !generatedCode.startsWith("//")) {
            showErrorNotification("Extraction Failed", "AI generated code but could not extract a valid test method name. Check 'idea.log' for details.")
            println("GEN_DEBUG: Failed to extract method name from: \n$generatedCode")
        } else if (generatedCode.startsWith("//")) {
            showErrorNotification("AI API Error", generatedCode.removePrefix("//").trim())
        }

        return Triple(generatedMethodName, usage, 0 to 0)
    }

    private fun showErrorNotification(title: String, message: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("Advanced Unit Test Generator")
            .createNotification(title, message, NotificationType.ERROR)
            .notify(project)
    }

    /**
     * Shows a balloon notification with the quality score and suggestions.
     */
    private fun showQualityNotification(className: String, report: QualityReport) {
        val type = when {
            report.score >= 80 -> NotificationType.INFORMATION
            report.score >= 50 -> NotificationType.WARNING
            else -> NotificationType.ERROR
        }
        val emoji = when {
            report.score >= 80 -> "✅"
            report.score >= 50 -> "⚠️"
            else -> "❌"
        }
        val suggestions = if (report.suggestions.isEmpty()) "No issues found."
        else report.suggestions.joinToString("\n• ", prefix = "• ")
        val message = "$emoji <b>$className</b> quality score: <b>${report.score}/100</b>\n$suggestions"

        NotificationGroupManager.getInstance()
            .getNotificationGroup("Advanced Unit Test Generator")
            .createNotification("Test Quality Report", message, type)
            .notify(project)
    }

    private fun extractSignature(name: String, params: String): String {
        val cleanParams = params.split(",")
            .map { it.trim().split(" ").lastOrNull { p -> p.isNotEmpty() && !p.all { c -> c.isLetterOrDigit() } } ?: it.trim().split(" ").first() }
            .joinToString(",") { it.trim().split(" ").first() }
        return "$name($cleanParams)"
    }

    /**
     * Smart merger that extracts imports, strips class wrappers, and appends to the class body.
     */
    private fun sanitizeAndMerge(existingText: String, aiCode: String, className: String, sourceImports: List<String> = emptyList()): String {
        // 1. Extract imports from AI code (supporting static imports)
        val importRegex = Regex("import(\\s+static)?\\s+[a-zA-Z0-9_*.]+\\s*;")
        val aiImportsList = importRegex.findAll(aiCode).map { it.value }.toMutableList()

        // Add all source imports to the list (ensuring they are preserved)
        aiImportsList.addAll(sourceImports)

        val aiImports = aiImportsList.toSet()

        // 2. Remove imports and package declaration from the raw AI output
        var cleanBody = aiCode.replace(importRegex, "")
        cleanBody = cleanBody.replace(Regex("package\\s+[a-zA-Z0-9_.]+;"), "")

        // 3. Strip class wrapper FIRST (brace-balanced) so the closing '}' of the
        //    AI-generated class never leaks into the merged output.
        val genericClassRegex = Regex("(?s)(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:public\\s+|private\\s+|protected\\s+)?(?:class|interface|enum)\\s+[a-zA-Z0-9_]+[^{]*\\{")
        val classMatch = genericClassRegex.find(cleanBody)
        if (classMatch != null) {
            val contentStart = classMatch.range.last + 1
            var balance = 1
            var pos = contentStart
            while (pos < cleanBody.length && balance > 0) {
                if (cleanBody[pos] == '{') balance++
                else if (cleanBody[pos] == '}') balance--
                pos++
            }
            cleanBody = if (balance == 0) {
                cleanBody.substring(contentStart, pos - 1)
            } else {
                cleanBody.substring(contentStart)
            }
        }

        // 4. Strip any conversational filler before the first real Java marker
        val markers = listOf("@Test", "@Mock", "@InjectMocks", "private ", "public ", "protected ", "void ", "@Before", "@After", "@DisplayName")
        var firstMarkerPos = Int.MAX_VALUE
        for (marker in markers) {
            val pos = cleanBody.indexOf(marker)
            if (pos != -1 && pos < firstMarkerPos) {
                firstMarkerPos = pos
            }
        }
        if (firstMarkerPos != Int.MAX_VALUE) {
            cleanBody = cleanBody.substring(firstMarkerPos)
        }

        // 5. Detect and strip ALL duplicate fields by name
        val existingFieldNames = aiFieldRegex.findAll(existingText).map { it.groupValues[1] }.toSet()
        val seenFields = existingFieldNames.toMutableSet()
        cleanBody = aiFieldRegex.replace(cleanBody) { match ->
            val fieldName = match.groupValues[1]
            if (seenFields.contains(fieldName)) ""
            else { seenFields.add(fieldName); match.value }
        }

        // 6. Detect and strip ALL duplicate methods by signature (name + params)
        val existingSignatures = aiMethodRegex.findAll(existingText).map {
            extractSignature(it.groupValues[1], it.groupValues[2])
        }.filter { !it.startsWith("if(") && !it.startsWith("for(") }.toSet()

        val seenSignatures = existingSignatures.toMutableSet()

        val sb = StringBuilder(cleanBody)
        aiMethodRegex.findAll(cleanBody).toList().reversed().forEach { match ->
            val methodName = match.groupValues[1]
            val params = match.groupValues[2]
            val signature = extractSignature(methodName, params)

            if (seenSignatures.contains(signature) || methodName == className) {
                val startPos = match.range.first
                var braceCount = 0
                var foundOpenBrace = false
                var endPos = -1
                for (i in match.range.last until cleanBody.length) {
                    if (cleanBody[i] == '{') {
                        braceCount++
                        foundOpenBrace = true
                    } else if (cleanBody[i] == '}') {
                        braceCount--
                        if (foundOpenBrace && braceCount == 0) {
                            endPos = i + 1
                            break
                        }
                    }
                }
                if (endPos != -1) {
                    for (i in startPos until endPos) {
                        sb.setCharAt(i, ' ')
                    }
                }
            } else {
                seenSignatures.add(signature)
            }
        }
        cleanBody = sb.toString()

        // 6.5 EMERGENCY FIX: Remove forced helper redirection
        if (cleanBody.contains("MockMultipartFile")) {
            cleanBody = cleanBody.replace(Regex("MockMultipartFile\\s+([a-zA-Z0-9_]+)\\s*=\\s*(?:ByteArrayOutputStream|\\s*;|\\s*$).*?;?", RegexOption.DOT_MATCHES_ALL)) { match ->
                val varName = match.groupValues[1]
                "// TODO: Complete MockMultipartFile $varName declaration\n"
            }
        }

        // 6.6 CLEANUP: Instruction / Task Header Stripping
        val instructionMarkers = listOf("@Test methods", "requirements", "following all", "TASK:", "Role:", "Objective:")
        cleanBody = cleanBody.lines().filter { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@filter true
            val isInstruction = instructionMarkers.any { marker -> trimmed.contains(marker, ignoreCase = true) }
            !(isInstruction && (trimmed.endsWith(":") || trimmed.length < 100 && !trimmed.contains(";") && !trimmed.contains("{")))
        }.joinToString("\n")

        // 6.7 CLEANUP: Whitespace & Newline Normalization
        cleanBody = cleanBody.replace(Regex(" {3,}"), " ")
        cleanBody = cleanBody.replace(Regex("\n{3,}"), "\n\n")

        // 6.8 CLEANUP: Multi-line Deduplication
        val finalLines = mutableListOf<String>()
        val seenBlocks = mutableSetOf<String>()

        for (line in cleanBody.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                finalLines.add("")
                continue
            }

            if (trimmed.startsWith("// Act") || trimmed.startsWith("// Assert") || trimmed.startsWith("// Arrange")) {
                val blockKey = trimmed
                if (seenBlocks.contains(blockKey)) {
                    continue
                }
                seenBlocks.add(blockKey)
            }
            finalLines.add(line)
        }
        cleanBody = finalLines.joinToString("\n")

        var finalBody = cleanBody.trim()

        // 7. Strip any lingering duplicate @InjectMocks for the same class
        if (existingText.contains("@InjectMocks")) {
            finalBody = finalBody.replace(
                Regex("@InjectMocks\\s+(?:private|public|protected)?\\s+${className}\\s+[a-zA-Z0-9_]+\\s*;"), ""
            )
        }

        // 8. Merge new unique imports into existing text
        val existingImports = importRegex.findAll(existingText).map { it.value }.toSet()
        val newUniqueImports = aiImports.filter { it !in existingImports }
        var resultText = existingText
        if (newUniqueImports.isNotEmpty()) {
            val lastImport = importRegex.findAll(existingText).lastOrNull()
            if (lastImport != null) {
                val insertPoint = lastImport.range.last + 1
                resultText = existingText.substring(0, insertPoint) + "\n" +
                        newUniqueImports.joinToString("\n") + existingText.substring(insertPoint)
            } else {
                val packageRegex = Regex("package\\s+[a-zA-Z0-9_.]+;\\s*")
                val pkgMatch = packageRegex.find(existingText)
                resultText = if (pkgMatch != null) {
                    val insertPoint = pkgMatch.range.last + 1
                    existingText.substring(0, insertPoint) + "\n" +
                            newUniqueImports.joinToString("\n") + "\n" + existingText.substring(insertPoint)
                } else {
                    newUniqueImports.joinToString("\n") + "\n\n" + existingText
                }
            }
        }

        // 9. Append body before the single class-closing '}'
        val lastBraceIndex = resultText.lastIndexOf('}')
        return if (lastBraceIndex != -1) {
            resultText.substring(0, lastBraceIndex) + "\n" + finalBody.trim() + "\n}\n"
        } else {
            resultText + "\n" + finalBody.trim()
        }
    }

    /**
     * Entry point from the user action for a single method.
     * Makes a single AI call — no self-correction retries.
     */
    fun generateTestForMethod(method: PsiMethod, containingClass: PsiClass, sourceFile: PsiFile) {
        com.intellij.openapi.progress.ProgressManager.getInstance().run(object : com.intellij.openapi.progress.Task.Backgroundable(project, "Generating Smart Test", true) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "Analyzing code and calling AI..."

                val (generatedMethodName, usage, _) = generateTestForMethodWithUsage(method, containingClass, sourceFile)

                val inputTokens = usage?.promptTokens ?: 0
                val outputTokens = usage?.completionTokens ?: 0

                if (generatedMethodName != null) {
                    ApplicationManager.getApplication().invokeLater {
                        // ── Success notification ──
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("Advanced Unit Test Generator")
                            ?.createNotification(
                                "Test Generated",
                                "<html>Test for <b>'${method.name}'</b> generated successfully.</html>",
                                NotificationType.INFORMATION
                            )?.notify(project)

                        // ── Token / Usage Summary ──
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("Advanced Unit Test Generator")
                            ?.createNotification(
                                "Token Usage Summary – Method Level",
                                "<html>" +
                                        "<b>Selection:</b> Method &mdash; <b>${method.name}</b><br/><br/>" +
                                        "<b>Input Tokens:</b> $inputTokens<br/>" +
                                        "<b>Output Tokens:</b> $outputTokens<br/>" +
                                        "<b>Total Tokens:</b> ${inputTokens + outputTokens}" +
                                        "</html>",
                                NotificationType.INFORMATION
                            )?.notify(project)
                    }
                }
            }
        })
    }

    /**
     * Tries to locate `src/test/java` for the current file and mirrors the package structure.
     */
    private fun getOrCreateTestDirectory(sourceFile: PsiFile): VirtualFile? {
        val (virtualFile, containingDir) = com.intellij.openapi.application.ReadAction.compute<Pair<VirtualFile?, VirtualFile?>, RuntimeException> {
            sourceFile.virtualFile to sourceFile.containingDirectory?.virtualFile
        }

        if (virtualFile == null) return containingDir

        // 1. Find the project/module root by looking for "src/main" or "src/test"
        val pathString = virtualFile.path
        val srcMainIndex = pathString.indexOf("/src/main/")
        val srcTestIndex = pathString.indexOf("/src/test/")

        val index = if (srcMainIndex != -1) srcMainIndex else if (srcTestIndex != -1) srcTestIndex else -1

        if (index == -1) {
            return sourceFile.containingDirectory?.virtualFile
        }

        val moduleRootPath = pathString.substring(0, index)
        val testJavaPath = "$moduleRootPath/src/test/java"

        // 2. Ensure src/test/java exists, create it if missing
        val localFileSystem = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
        var testRootDir = localFileSystem.findFileByPath(testJavaPath) ?: localFileSystem.refreshAndFindFileByPath(testJavaPath)

        if (testRootDir == null) {
            val moduleRootDir = localFileSystem.refreshAndFindFileByPath(moduleRootPath) ?: run {
                return com.intellij.openapi.application.ReadAction.compute<VirtualFile?, RuntimeException> {
                    sourceFile.containingDirectory?.virtualFile
                }
            }
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                var current = moduleRootDir
                for (part in listOf("src", "test", "java")) {
                    var next = current.findChild(part)
                    if (next == null) {
                        next = current.createChildDirectory(this, part)
                    }
                    current = next
                }
                testRootDir = current
            }
        }

        val finalTestRoot = testRootDir ?: run {
            return com.intellij.openapi.application.ReadAction.compute<VirtualFile?, RuntimeException> {
                sourceFile.containingDirectory?.virtualFile
            }
        }

        // 3. Get the package name (e.g., com.example.demo)
        val packageName = com.intellij.openapi.application.ReadAction.compute<String, RuntimeException> {
            (sourceFile as? PsiClassOwner)?.packageName ?: ""
        }

        if (packageName.isEmpty()) {
            return finalTestRoot
        }

        // 4. Traverse and create the package hierarchy inside src/test/java
        var currentDir: VirtualFile = finalTestRoot
        val packages = packageName.split(".")

        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            for (pkg in packages) {
                var child = currentDir.findChild(pkg)
                if (child == null) {
                    child = currentDir.createChildDirectory(this@TestGenerationService, pkg)
                }
                currentDir = child
            }
        }

        return currentDir
    }
}
