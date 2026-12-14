@import java.util.List
@import org.hydrogen.domain.ai.AiAvailability
@import org.hydrogen.domain.ai.AiConversation
@import org.hydrogen.domain.ai.AiMessage
@import org.hydrogen.domain.ai.AiProvenanceEntry
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param AiAvailability availability
@param List<AiConversation> conversations
@param AiConversation activeConversation
@param List<AiMessage> messages
@param String draftPrompt
@param boolean isDistrictAdmin
@param String error
@param String notice
<%-- Ask AI as a page: the conversation in the main column, and at the right the standing note on what the AI can see,
     the person's threads and the privacy posture. The question is a filled accent block, the answer a flat white box
     with deep purple AI attribution; every query the AI ran is listed under its answer. Titles, answers and SQL keep data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = "Ask AI",
    heading = "Ask AI",
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${conversations.size()}</b> threads</span>`,
    headerActions = @`
        @if (availability.available())
            <a class="app-button app-button--standard" href="/ai">@template.layout.icon(name = "add")New thread</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Data workspace", href = "/data")
        @template.layout.pivot(label = "Ask AI", href = "/ai", current = true)
        @template.layout.pivot(label = "Block reports", href = "/reports")
        @if (isDistrictAdmin)
            @template.layout.pivot(label = "AI settings", href = "/district/ai-settings")
            @template.layout.pivot(label = "Custom fields", href = "/district/custom-fields")
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/ai.css">
        <div class="ai-page">
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <div class="b3c-cols">
                <div class="ai-stack">
                    @if (!availability.available())
                        <section class="b3c-box ai-unavailable" aria-labelledby="ai-off-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="ai-off-title">Ask AI unavailable</h2><span class="b3c-box__meta">${availability.providerPresent() ? "Disabled or unverified" : "No provider JAR"}</span></div>
                            <p class="b3c-note" role="status" data-ai-unavailable>${availability.reason()}</p>
                            <p class="b3c-note">Ask AI runs only when an approved provider JAR is installed and Zero Data Retention is verified.</p>
                        </section>
                    @else
                        <section class="b3c-box" aria-labelledby="ai-thread-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ai-thread-title">@if (activeConversation != null)<span data-pii-blur>${activeConversation.title()}</span>@else New question@endif</h2>
                                <span class="b3c-box__meta">ZDR verified (${availability.detectedProviderId()})</span>
                            </div>

                            @if (activeConversation != null)
                                <div class="ai-thread" aria-label="Conversation messages" aria-live="polite"
                                     data-ai-conversation-id="${activeConversation.id()}"
                                     data-ai-stream-url="/ai/conversations/${activeConversation.id()}/stream">
                                    @for (AiMessage msg : messages)
                                        @if (!"tool".equals(msg.role()))
                                            <article class="ai-msg ${"user".equals(msg.role()) ? "ai-msg--user" : "ai-msg--ai"}" data-ai-role="${msg.role()}">
                                                <p class="ai-msg__who">${"user".equals(msg.role()) ? "You" : "Ask AI"}</p>
                                                @if ("user".equals(msg.role()))
                                                    <p class="ai-msg__text" data-pii-blur>${msg.content()}</p>
                                                @else
                                                    <div class="ai-answer">
                                                        <p class="ai-msg__text" data-pii-blur>${msg.content()}</p>
                                                        @if (!msg.provenance().isEmpty())
                                                            <details class="ai-prov">
                                                                <summary>SQL provenance (<span class="b3c-num">${msg.provenance().size()}</span> ${msg.provenance().size() == 1 ? "query" : "queries"})</summary>
                                                                <ul>
                                                                    @for (AiProvenanceEntry prov : msg.provenance())
                                                                        <li data-pii-blur>
                                                                            <code>${prov.sql()}</code>
                                                                            <span>(<span class="b3c-num">${prov.rowCount()}${prov.truncated() ? "+" : ""}</span> rows${prov.truncated() ? ", first rows only" : ""})</span>
                                                                        </li>
                                                                    @endfor
                                                                </ul>
                                                            </details>
                                                        @endif
                                                    </div>
                                                @endif
                                            </article>
                                        @endif
                                    @endfor
                                </div>
                            @endif

                            <form method="post" action="/ai/conversations" data-ai-prompt-form>
                                @template.layout.csrf()
                                @if (activeConversation != null)
                                    <input type="hidden" name="conversationId" value="${activeConversation.id()}">
                                @endif
                                <div class="ai-compose">
                                    <label for="ai-prompt">Question</label>
                                    <textarea id="ai-prompt" name="prompt" rows="3" maxlength="8000" required>${draftPrompt}</textarea>
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "auto_awesome")Ask question</button>
                                </div>
                            </form>
                        </section>
                    @endif
                </div>

                <aside class="ai-stack" aria-label="About Ask AI">
                    <section class="b3c-box" aria-labelledby="ai-see-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="ai-see-title">What the AI can see</h2></div>
                        <p class="ai-see"><strong>Your question and the reporting views your role can reach.</strong> It reads data with read-only queries under your own student reach, never the restricted clinical plan details, and lists every query it ran under its answer.</p>
                    </section>
                    @if (!conversations.isEmpty())
                        <section class="b3c-box" aria-labelledby="ai-threads-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="ai-threads-title">Your threads</h2><span class="b3c-box__meta b3c-num">${conversations.size()}</span></div>
                            <ul class="ai-threads">
                                @for (AiConversation item : conversations)
                                    !{var current = activeConversation != null && activeConversation.id() == item.id();}
                                    <li>
                                        <a href="/ai?conversationId=${item.id()}"
                                           aria-current="${current ? "page" : null}"><span data-pii-blur>${item.title()}</span></a>
                                    </li>
                                @endfor
                            </ul>
                        </section>
                    @endif
                </aside>
            </div>
        </div>
    `
)
