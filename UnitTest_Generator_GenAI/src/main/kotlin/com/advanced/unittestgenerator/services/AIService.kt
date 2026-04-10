package com.advanced.unittestgenerator.services

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.json.JSONObject

data class TokenUsage(val promptTokens: Int, val completionTokens: Int, val totalTokens: Int)
data class AIResponse(val content: String, val usage: TokenUsage? = null)

@Service(Service.Level.PROJECT)
class AIService(private val project: Project) {

    private val apiKey = System.getenv("MISTRAL_API_KEY") ?: "free-key"
//    private val apiKey1 = System.getenv("GROQ_API_KEY") ?: "free-key"
    private val endpoint = "https://api.mistral.ai/v1/chat/completions"
    private val client = HttpClient.newHttpClient()

    fun generateTestForCode(
        sourceCode: String,
        dependencies: List<String>,
        className: String,
        packageName: String,
        isAppending: Boolean,
        existingMethods: List<String> = emptyList(),
        sourceImports: List<String> = emptyList(),
        helperMethods: String = ""
    ): AIResponse {
        val prompt = buildPrompt(sourceCode, dependencies, className, packageName, isAppending, existingMethods, sourceImports, helperMethods)
        return callMistralApi(prompt, isAppending, sourceCode, className)
    }

    private fun buildPrompt(
        sourceCode: String,
        dependencies: List<String>,
        className: String,
        packageName: String,
        isAppending: Boolean,
        existingMethods: List<String>,
        sourceImports: List<String>,
        helperMethods: String
    ): String {
        val mocks = dependencies.filter { it.startsWith("FIELD: (OBJECT)") }
            .joinToString(", ") { it.split(" ").last() }

        val nonMockableFields = dependencies.filter { it.startsWith("FIELD: (NON-MOCKABLE)") }
            .map { it.removePrefix("FIELD: (NON-MOCKABLE)").trim() }
            .joinToString("\n    ")

        val hints = dependencies.filter { it.startsWith("HINT:") }
            .joinToString("\n    ")

        val contextualMappings = dependencies.filter { it.startsWith("CONTEXT:") }
            .map { it.removePrefix("CONTEXT:").trim() }
            .joinToString("\n    ")

        val dtoDefinitions = dependencies.filter { it.startsWith("DTO_DEF:") }
            .map { it.removePrefix("DTO_DEF:").trim() }
            .joinToString("\n    ")

        val existing = if (existingMethods.isNotEmpty()) {
            "- These methods and helper signatures ALREADY exist in the test class. DO NOT regenerate them and ALWAYS use their exact parameter counts: ${existingMethods.joinToString(", ")}"
        } else {
            "- No existing methods."
        }

        val importsToRef = if (sourceImports.isNotEmpty()) {
            "Verified Source Imports (Use these package paths for any classes mentioned): \n    ${sourceImports.joinToString("\n    ")}"
        } else ""

        val strictMappings = if (contextualMappings.isNotEmpty()) {
            "STRICT Class Mappings (CRITICAL: Use these EXACT fully qualified names for these classes):\n    $contextualMappings"
        } else ""

        val strictDefinitions = if (dtoDefinitions.isNotEmpty()) {
            "STRICT Field Definitions (CRITICAL: Use EXACTLY these fields when calling getters/setters on DTOs. e.g. for `String sponsorName` use `setSponsorName()`):\n    $dtoDefinitions"
        } else ""

        val nonMockableSection = if (nonMockableFields.isNotEmpty()) {
            "NON-MOCKABLE Fields (CRITICAL: These are primitives or Strings. NEVER use @Mock on these. Set them directly or via ReflectionTestUtils):\n    $nonMockableFields"
        } else ""

        val helpersContext = if (helperMethods.isNotBlank()) {
            "Internal Helper Methods (DO NOT mock these; reference their code to see which underlying dependencies to mock instead):\n$helperMethods"
        } else ""

        val multipartHelpers = if (dependencies.any { it.contains("MultipartFile") }) {
            """
            INLINING REQUIREMENT:
            If you need a MockMultipartFile (e.g., for Docx, RTF, or PDF), create the bytes DIRECTLY inside the test case's Arrange phase using try-with-resources. 
            Example for Docx:
            try (XWPFDocument doc = new XWPFDocument()) {
                doc.createParagraph().createRun().setText("content");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                doc.write(out);
                MockMultipartFile file = new MockMultipartFile("files", "test.docx", "application/octet-stream", out.toByteArray());
                ... 
            }
            PDF Note: For PDF, use a library like iText or simply provide valid PDF byte signatures if needed.
            """.trimIndent()
        } else ""

        val instructions = """
        [SYSTEM]
        You are a Senior Java Test Engineer. Output ONLY valid Java source code.
        
        [CONTEXT]
        Frameworks: JUnit 5, Mockito 5, Spring Boot 3+, AssertJ.
        Target Class: $className
        Target Package: $packageName
        Available Mocks: $mocks
        Hints: $hints
        $nonMockableSection
        Existing Signatures: $existing
        $importsToRef
        $strictMappings
        $strictDefinitions
        
        $helpersContext
        
        $multipartHelpers
 
        [STRICT RULES]
        1. NO conversational text, NO headers, NO "Here is your code".
        2. NO markdown wrappers (```java). Output RAW code starting with imports or @Test.
        3. APPEND MODE: If `isAppending` is true, output ONLY the new @Test methods. NO class wrapper, NO redundant @Mock fields that already exist in "Available Mocks".
        4. STRUCTURE: Every test method MUST be divided into exactly three sections separated by blank lines and prefixed with these exact comments: `// Arrange`, `// Act`, and `// Assert`. Do not omit these comments.
        5. NAMING: NEVER guess or shorten class names. Do NOT use `Product` if the source/context only mentions `ProductDTO`. Always use the EXACT class names provided in the context.
        6. ENTITY HINTS: In this project, classes ending in `DTO` (e.g., `ProductDTO`) are often the actual `@Entity` classes and should be used directly in Arrange/Act phases if they are the ones identified in the source code.
        7. MOCKING: NEVER mock primitive types (boolean, int, long, double, etc.) or java.lang.String. Mockito will fail if you try.
        8. PRIMITIVES & @VALUE: For primitive fields or fields marked with @Value, declare them as regular private fields and use `ReflectionTestUtils.setField(targetObject, "fieldName", value)` in the Arrange section.
        9. NO INSTRUCTIONS: Never output lines like "@Test methods for..."
        10. COMPLETE CODE: Every variable assignment must be finished.
        11. NO HELPER METHODS: Do NOT generate separate private helper methods. ALL logic (including dummy file creation) MUST be inlined inside the @Test method.
        12. IMPORTS: Ensure all necessary imports (XWPFDocument, MockMultipartFile, ReflectionTestUtils, etc.) are included.
        13. ZERO TOLERANCE FOR HALLUCINATION: If a class like 'ProductDTO' is listed in 'STRICT Class Mappings', you MUST use that package. DO NOT invent package names like '.dao.' if the mapping says '.dto.'.
        14. MINIMIZE MOCKS: ONLY mock dependencies that are actually used/invoked in the code path being tested.
        15. SAME PACKAGE: If a class mentioned in the code is NOT in 'Verified Source Imports' or 'STRICT Class Mappings', assume it is in the same package as the Target Class ($packageName).
        16. EXISTING METHODS: DO NOT regenerate any methods listed in 'Existing Signatures'.
        """.trimIndent()

        return if (isAppending) {
            """
        $instructions

        TASK: Append new @Test methods for the following method body in existing class ${className}Test.
        Existing package: $packageName

        METHOD TO TEST:
        $sourceCode
        """.trimIndent()
        } else {
            """
        $instructions

        TASK: Create a complete, compilable test class ${className}Test for package '$packageName'.

        SOURCE CODE TO TEST:
        $sourceCode
        """.trimIndent()
        }
    }

    /**
     * Calls Mistral API with network-level retries only (for 429 rate-limit and 5xx server errors).
     * These are HTTP-level failures — the model never processes the request, so no tokens are consumed.
     * This is NOT self-correction; it is transport reliability.
     */
    private fun callMistralApi(prompt: String, isAppending: Boolean, sourceCode: String, className: String): AIResponse {
        if (apiKey.isBlank()) {
            return AIResponse(generateMockFallbackTest(sourceCode, className, isAppending))
        }

        var lastError = ""
        var retryDelay = 5000L
        val maxNetworkRetries = 3

        for (attempt in 0..maxNetworkRetries) {
            try {
                val jsonBody = JSONObject().apply {
                    put("model", "mistral-large-latest")
                    put("messages", org.json.JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", prompt)
                        })
                    })
                    put("temperature", 0.1)
                }

                val request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $apiKey")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody.toString()))
                    .build()

                val response = client.send(request, HttpResponse.BodyHandlers.ofString())

                if (response.statusCode() == 200) {
                    val jsonResponse = JSONObject(response.body())
                    val content = jsonResponse
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                        .replace("```java", "")
                        .replace("```kotlin", "")
                        .replace("```", "")
                        .trim()

                    val usageJson = jsonResponse.optJSONObject("usage")
                    val usage = if (usageJson != null) {
                        TokenUsage(
                            usageJson.optInt("prompt_tokens"),
                            usageJson.optInt("completion_tokens"),
                            usageJson.optInt("total_tokens")
                        )
                    } else null

                    return AIResponse(content, usage)

                } else if (response.statusCode() == 429 || response.statusCode() in 500..599) {
                    // Network-level failures: rate-limit or server error.
                    // The model never ran, so no tokens were consumed — safe to retry.
                    val statusName = if (response.statusCode() == 429) "Rate Limit" else "Server Error"
                    if (attempt < maxNetworkRetries) {
                        Thread.sleep(retryDelay)
                        retryDelay *= 2
                        continue
                    }
                    lastError = "Mistral API $statusName (${response.statusCode()}) after $maxNetworkRetries retries. Please try again later."

                } else if (response.statusCode() == 401) {
                    lastError = "401 Unauthorized: The MISTRAL_API_KEY is invalid."
                } else if (response.statusCode() == 403) {
                    lastError = "403 Forbidden: API key restricted or IP blocked."
                } else if (response.statusCode() == 404) {
                    lastError = "404 Not Found: Check the API endpoint URL."
                } else {
                    val bodySnippet = response.body().take(100)
                    lastError = "Mistral API Error: ${response.statusCode()} - $bodySnippet"
                }
            } catch (e: Exception) {
                lastError = "Exception calling AI API: ${e.javaClass.simpleName} (${e.message ?: "no message"})"
                if (attempt < maxNetworkRetries && (e is java.io.IOException || e is java.net.http.HttpTimeoutException)) {
                    Thread.sleep(retryDelay)
                    retryDelay *= 2
                    continue
                }
                e.printStackTrace()
            }
            break
        }
        return AIResponse("// $lastError")
    }

    private fun generateMockFallbackTest(sourceCode: String, className: String, isAppending: Boolean): String {
        val fallbackMethodName = Regex("fun ([a-zA-Z0-9_]+)").find(sourceCode)?.groupValues?.get(1)
            ?: Regex("([a-zA-Z0-9_]+)\\s*\\(").find(sourceCode)?.groupValues?.get(1)
            ?: "generatedMethod"

        val methods = """
            @Test
            void test${fallbackMethodName.replaceFirstChar { it.uppercase() }}_PositiveScenario() {
                // Arrange
                // Placeholder test because API call failed.
                
                // Act
                // Call the method when API is available.
                
                // Assert
                assertTrue(true, "Fallback test executed");
            }

            @Test
            void test${fallbackMethodName.replaceFirstChar { it.uppercase() }}_ReturnsNullWhenInvalid() {
                // Arrange
                // when(dependency.someMethod(any())).thenReturn(null);
                
                // Act
                // var result = service.${fallbackMethodName}(...);
                
                // Assert
                // assertNull(result);
            }
        """.trimIndent()

        return if (isAppending) {
            methods
        } else {
            """
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.extension.ExtendWith;
            import org.mockito.junit.jupiter.MockitoExtension;
            import static org.junit.jupiter.api.Assertions.*;

            @ExtendWith(MockitoExtension.class)
            public class ${className}Test {
                
$methods
            }
            """.trimIndent()
        }
    }
}
