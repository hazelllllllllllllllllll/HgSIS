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
@template.layout.b3c_shell(
    pageTitle = "Ask AI",
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b>${conversations.size()}</b> threads</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item${activeConversation == null ? " is-active" : ""}" href="/ai">Ask AI</a></li>
            <li><a class="b3c-tree-item" href="/reports">Block reports</a></li>
            @if (isDistrictAdmin)
                <li><a class="b3c-tree-item" href="/district/ai-settings">AI settings</a></li>
                <li><a class="b3c-tree-item" href="/district/custom-fields">Custom fields</a></li>
            @endif
        </ul>
        @if (!conversations.isEmpty())
            <div class="b3c-sec-head"><span>@template.layout.icon(name = "forum")Your threads</span></div>
            <ul class="b3c-tree-list">
                @for (AiConversation item : conversations)
                    !{var current = activeConversation != null && activeConversation.id() == item.id();}
                    <li>
                        <a class="b3c-tree-item${current ? " is-active" : ""}"
                           href="/ai?conversationId=${item.id()}"
                           aria-current="${current ? "page" : null}"><span data-pii-blur>${item.title()}</span></a>
                    </li>
                @endfor
            </ul>
        @endif
    `,
    main = @`
        <h1 class="b3c-name">Ask AI</h1>
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        @if (!availability.available())
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "lock")Ask AI unavailable</span>
                <span class="b3c-sec-meta">${availability.providerPresent() ? "Disabled or unverified" : "No provider JAR"}</span>
            </div>
            <p class="b3c-flag b3c-flag-warn" role="status" data-ai-unavailable>${availability.reason()}</p>
            <p class="b3c-note">
                Ask AI runs only when an approved provider JAR is installed and Zero Data Retention is verified.
            </p>
        @else
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "auto_awesome")@if (activeConversation != null)<span data-pii-blur>${activeConversation.title()}</span>@else New question@endif</span>
                <span class="b3c-sec-meta">ZDR verified (${availability.detectedProviderId()})</span>
            </div>

            @if (activeConversation != null)
                <section aria-label="Conversation messages"
                         data-ai-conversation-id="${activeConversation.id()}"
                         data-ai-stream-url="/ai/conversations/${activeConversation.id()}/stream">
                    @for (AiMessage msg : messages)
                        @if (!"tool".equals(msg.role()))
                            <article class="b3c-message" data-ai-role="${msg.role()}">
                                <strong>${"user".equals(msg.role()) ? "You" : "Ask AI"}</strong>
                                <p data-pii-blur>${msg.content()}</p>
                                @if (!msg.provenance().isEmpty())
                                    <details>
                                        <summary>SQL provenance (${msg.provenance().size()} ${msg.provenance().size() == 1 ? "query" : "queries"})</summary>
                                        <ul>
                                            @for (AiProvenanceEntry prov : msg.provenance())
                                                <li data-pii-blur>
                                                    <code>${prov.sql()}</code>
                                                    <span class="b3c-sec-meta">(${prov.rowCount()}${prov.truncated() ? "+" : ""} rows${prov.truncated() ? ", first rows only" : ""})</span>
                                                </li>
                                            @endfor
                                        </ul>
                                    </details>
                                @endif
                            </article>
                        @endif
                    @endfor
                </section>
            @endif

            <form method="post" action="/ai/conversations" data-ai-prompt-form>
                @template.layout.csrf()
                @if (activeConversation != null)
                    <input type="hidden" name="conversationId" value="${activeConversation.id()}">
                @endif
                <table class="b3c-table">
                    <tbody>
                        <tr>
                            <th scope="row"><label for="ai-prompt">Question</label></th>
                            <td>
                                <textarea id="ai-prompt" name="prompt" rows="3" maxlength="8000" required>${draftPrompt}</textarea>
                            </td>
                        </tr>
                    </tbody>
                </table>
                <button type="submit" class="b3c-primary">Ask question</button>
            </form>
        @endif
    `,
    rail = @`
        @if (availability.available())
            <a class="b3c-primary" href="/ai">New thread</a>
        @endif
        <h2 class="b3c-act-head">Privacy posture</h2>
        <p class="b3c-note">
            Queries run read-only under your own student reach with AI isolation enabled, so restricted clinical plan details are never readable.
        </p>
    `
)
