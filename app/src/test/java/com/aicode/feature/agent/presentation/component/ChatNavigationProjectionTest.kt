package com.aicode.feature.agent.presentation.component

import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.AgentNotificationTimelineEntry
import com.aicode.feature.agent.domain.notification.DefaultAgentEventInjector
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.presentation.AgentUIMessage
import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import com.aicode.feature.agent.presentation.ChatNavigationMarker
import com.aicode.feature.agent.presentation.ChatNotificationTimelineEvent
import com.aicode.feature.agent.presentation.MessageRole
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatNavigationProjectionTest {
    @Test
    fun sourceUserResolvesToSyntheticNotificationBetweenItsOriginalNeighbors() {
        val before = message("before", MessageRole.USER, 10)
        val source = message("supplement", MessageRole.USER, 20, "Keep the current state")
        val after = message("after", MessageRole.ASSISTANT, 30)
        val event = userEvent("accepted", source.id, 20, source.content)
        val messages = listOf(before, source, after)

        val rendered = render(messages, listOf(event))
        val index = findChatMessageIndex(rendered, source.id)

        assertEquals(listOf(before.id, "chat-notification:accepted", after.id), rendered.map { it.key })
        assertEquals(1, index)
        assertEquals(setOf(source.id), rendered[index].navigationMessageIds)
        assertEquals(ChatNotificationTone.USER, rendered[index].notification?.tone)
        assertEquals(source.content, rendered[index].notification?.detail)
        assertEquals("notification:accepted", rendered[index].message.id)
        assertFalse(rendered.any { it.key == source.id })
        val grouped = projectSubAgentGroup(rendered, "parent")
        assertEquals("chat-notification:accepted", grouped.lazyKeyAt(findSubAgentGroupMessageIndex(grouped, source.id)))
    }

    @Test
    fun parsedLegacyUserCarrierRetainsItsAliasWhenTimelineDeduplicatesTheDisplayRow() {
        val event = userEvent("legacy-user-event", null, 20, "Inspect the result")
        val source = legacyUserCarrier("legacy-user", 20, event.entry.notification)
        val parsed = parseSubAgentNotificationMetadata(source.content)
        assertEquals(listOf("user_message"), parsed.map { it.kind })
        assertEquals(event.entry.notification.eventId, parsed.single().eventId)
        assertEquals(event.entry.notification.message, parsed.single().body)

        val rendered = projectMessageRows(listOf(source), listOf(event))

        assertEquals(listOf("chat-notification:legacy-user-event"), rendered.map { it.key })
        assertEquals(setOf(source.id), rendered.single().navigationMessageIds)
        assertEquals(0, findChatMessageIndex(rendered, source.id))
        assertEquals("Inspect the result", rendered.single().notification?.detail)
    }

    @Test
    fun missingSourceDoesNotInferAliasFromRequestIdentityOrMatchingUserText() {
        val user = message("current-user", MessageRole.USER, 100, "Same text")
        val answer = message("answer", MessageRole.ASSISTANT, 300)
        val event = userEvent("unassociated", null, 200, user.content)

        val rendered = render(listOf(user, answer), listOf(event))
        val notice = rendered.single { it.key == "chat-notification:unassociated" }

        assertTrue(notice.navigationMessageIds.isEmpty())
        assertEquals(-1, findChatMessageIndex(rendered, event.entry.notification.sourceId))
        assertEquals(-1, findChatMessageIndex(rendered, "unloaded-source"))
        assertEquals(user.id, rendered[findChatMessageIndex(rendered, user.id)].key)
        assertEquals(listOf(user.id, notice.key, answer.id), rendered.map { it.key })
    }

    @Test
    fun userEventsBeforeTheLoadedWindowDoNotAcquireAnUnrelatedVisibleTarget() {
        val user = message("loaded-user", MessageRole.USER, 100)
        val answer = message("loaded-answer", MessageRole.ASSISTANT, 200)
        val events = listOf(
            userEvent("old-without-source", null, 20),
            userEvent("old-with-source", "unloaded-user", 30)
        )

        val rendered = render(listOf(user, answer), events)
        val projection = projectSubAgentGroup(rendered, "parent")

        assertEquals(listOf(user.id, answer.id), rendered.map { it.key })
        assertTrue(rendered.all { it.navigationMessageIds.isEmpty() })
        assertEquals(-1, findSubAgentGroupMessageIndex(projection, "unloaded-user"))
        assertEquals(-1, findChatMessageIndex(rendered, "chat-notification:old-without-source"))
        assertEquals(-1, findChatMessageIndex(rendered, "chat-notification:old-with-source"))
    }

    @Test
    fun anotherSessionProjectionDoesNotRetainTheFormerSessionsUserAliases() {
        val first = message("first-session-user", MessageRole.USER, 10, "Shared text")
        val initial = projectSubAgentGroup(render(listOf(first), listOf(userEvent("first-event", first.id, 10))), "first")
        assertEquals("chat-notification:first-event", initial.lazyKeyAt(findSubAgentGroupMessageIndex(initial, first.id)))
        val other = message("other-session-user", MessageRole.USER, 10, first.content)

        val current = projectSubAgentGroup(render(listOf(other)), "other")

        assertEquals(-1, findSubAgentGroupMessageIndex(current, first.id))
        assertEquals(-1, findSubAgentGroupMessageIndex(current, "chat-notification:first-event"))
        assertEquals(0, findSubAgentGroupMessageIndex(current, other.id))
        assertTrue(current.items.all { it.navigationMessageIds.isEmpty() })
    }

    @Test
    fun systemNotificationsDoNotImpersonateTheirCarrierAsAUserAlias() {
        val carrier = message("system-carrier", MessageRole.USER, 10, BACKGROUND_NOTIFICATION_PREFIX)
            .copy(isBackgroundNotification = true)
        val events = listOf(AgentNotificationKind.BACKGROUND_TASK, AgentNotificationKind.SUBAGENT, AgentNotificationKind.AGENT_MESSAGE)
            .mapIndexed { index, kind ->
                ChatNotificationTimelineEvent(
                    AgentNotificationTimelineEntry(index.toLong(), 10L + index, PendingNotification(
                        kind, "system-source-$index", "System event", NotificationOutcome.COMPLETED,
                        message = "Public result", eventId = "system-$index"
                    )), carrier.id
                )
            }

        val rendered = projectMessageRows(listOf(carrier), events)

        assertEquals(3, rendered.size)
        assertTrue(rendered.all { it.notification != null && it.notification.tone != ChatNotificationTone.USER })
        assertTrue(rendered.all { it.navigationMessageIds.isEmpty() })
        assertEquals(-1, findChatMessageIndex(rendered, carrier.id))
        assertEquals(-1, findSubAgentGroupMessageIndex(projectSubAgentGroup(rendered, "parent"), carrier.id))
    }

    @Test
    fun mixedRecognizedAndUnknownPrefixRetainsItsOriginalNavigableSource() {
        val event = userEvent("mixed-user-event", "mixed-source", 20, "Preserve this input")
        val source = legacyUserCarrier("mixed-source", 20, event.entry.notification).let { carrier ->
            carrier.copy(content = carrier.content +
                "\n<custom-notification><payload>Unknown public input</payload></custom-notification>")
        }
        val parsed = parseSubAgentNotificationMetadata(source.content)
        assertTrue(parsed.any { it.kind == "user_message" })
        assertTrue(parsed.any { it.kind == null })

        val rendered = projectMessageRows(listOf(source), listOf(event))
        val projection = projectSubAgentGroup(rendered, "parent")

        assertEquals(listOf(source.id), rendered.map { it.key })
        assertEquals(source.content, rendered.single().message.content)
        assertEquals(source.id, projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, source.id)))
        assertFalse(rendered.any { it.notification != null })
    }

    @Test
    fun ordinaryUserTextBeginningWithNotificationPrefixKeepsItsDirectTarget() {
        val source = message("quoted-prefix", MessageRole.USER, 10,
            BACKGROUND_NOTIFICATION_PREFIX + "\nThe user is quoting a notification")
        val answer = message("answer", MessageRole.ASSISTANT, 20)

        val rendered = render(listOf(source, answer))

        assertEquals(listOf(source.id, answer.id), rendered.map { it.key })
        assertEquals(0, findChatMessageIndex(rendered, source.id))
        assertEquals(source.content, rendered.first().message.content)
        assertTrue(rendered.all { it.navigationMessageIds.isEmpty() })
        assertTrue(rendered.all { it.notification == null })
    }

    @Test
    fun severalNoticesForOneSourceCreateNoDuplicateUserBubbleAndKeepOneStableTarget() {
        val source = message("one-input", MessageRole.USER, 10)
        val first = userEvent("first-notice", source.id, 20, "First public notice")
        val second = userEvent("second-notice", source.id, 30, "Second public notice")

        val rendered = render(listOf(source), listOf(second, first, first))

        assertEquals(listOf("chat-notification:first-notice", "chat-notification:second-notice"), rendered.map { it.key })
        assertEquals(rendered.size, rendered.map { it.key }.toSet().size)
        assertTrue(rendered.all { it.navigationMessageIds == setOf(source.id) })
        assertTrue(rendered.none { it.message.role == MessageRole.USER || it.message.id == source.id })
        assertEquals(0, findChatMessageIndex(rendered, source.id))
        assertEquals(1, findChatMessageIndex(rendered, "chat-notification:second-notice"))
    }

    @Test
    fun collapsedTurnRevealsTheSameUserAliasAfterItsProcessIsExpanded() {
        val source = message("supplement-source", MessageRole.USER, 10)
        val tool = message("tool", MessageRole.TOOL, 20)
        val event = userEvent("folded-user", source.id, 30)
        val answer = message("answer", MessageRole.ASSISTANT, 40)
        val next = message("next", MessageRole.USER, 50)
        val messages = listOf(source, tool, answer, next)
        val turn = turnKeyOf(source.id)
        val collapsedTree = projectChatNotificationItems(buildChatItems(messages), messages, listOf(event), emptyList(), emptyMap())
        val header = collapsedTree.single { it.turnHeader?.key == turn }
        val nested = header.turnProcess.single { source.id in it.navigationMessageIds }
        assertEquals(source.id, header.message.id)
        assertEquals("chat-notification:folded-user", nested.key)
        assertEquals(turn, nested.chatTurnKey)
        assertEquals(-1, findChatMessageIndex(collapsedTree, source.id))
        val collapsed = projectSubAgentGroup(flattenChatProcesses(collapsedTree), "parent")
        assertEquals(-1, findSubAgentGroupMessageIndex(collapsed, source.id))
        assertEquals(listOf("$turn#header", answer.id, next.id), collapsed.bodyItems.map { it.key })

        val expanded = projectSubAgentGroup(render(messages, listOf(event), mapOf(turn to true)), "parent")
        val index = findSubAgentGroupMessageIndex(expanded, source.id)

        assertEquals("chat-notification:folded-user", expanded.lazyKeyAt(index))
        assertTrue(index > expanded.lazyIndexOfKey("$turn#header"))
        assertTrue(index < expanded.lazyIndexOfKey(answer.id))
        assertEquals(nested.navigationMessageIds, expanded.items.single { it.key == nested.key }.navigationMessageIds)
        assertFalse(expanded.items.any { it.key == source.id })
    }

    @Test
    fun runningTurnKeepsUserNotificationAliasVisibleWithoutAProcessHeaderRow() {
        val root = message("running-root", MessageRole.USER, 10)
        val tool = message("running-tool", MessageRole.TOOL, 20)
        val event = userEvent("running-user-event", "running-carrier", 30)
        val source = backgroundCarrier("running-carrier", 30, event.entry.notification)
        val turn = turnKeyOf(root.id)

        val rendered = render(listOf(root, tool, source), listOf(event), activeTurnKey = turn)
        val projection = projectSubAgentGroup(rendered, "parent", activeTurnKey = turn)

        assertEquals(listOf(root.id, tool.id, "chat-notification:running-user-event"), rendered.map { it.key })
        assertTrue(rendered.none { it.turnHeader != null })
        assertEquals("chat-notification:running-user-event", projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, source.id)))
        assertEquals(turn, rendered.last().chatTurnKey)
    }

    @Test
    fun aliasAndChildFooterNavigationAccountForExactlyOnePermanentActiveSlot() {
        val root = message("active-root", MessageRole.USER, 10)
        val dispatch = message("child-dispatch", MessageRole.TOOL, 20)
        val messages = listOf(root, dispatch)
        val turn = turnKeyOf(root.id)
        val event = userEvent("active-user-event", root.id, 10)
        val withNotice = render(messages, listOf(event), activeTurnKey = turn)
        val capsule = SubAgentTurnCapsule(turn, SubAgentTimelineCapsule("child", dispatch.id),
            setOf(dispatch.id, "child-notice-carrier"), "parent")
        val items = insertSubAgentTurnItems(withNotice, listOf(capsule), messages)

        val projection = projectSubAgentGroup(items, "parent", activeTurnKey = turn)
        val footer = projection.footerItems.single()
        val footerIndex = findSubAgentGroupMessageIndex(projection, "child-notice-carrier")

        assertEquals(listOf("chat-notification:active-user-event", dispatch.id), projection.bodyItems.map { it.key })
        assertEquals(0, findSubAgentGroupMessageIndex(projection, root.id))
        assertEquals(projection.bodyItems.size + 1, footerIndex)
        assertEquals(footer.key, projection.lazyKeyAt(footerIndex))
        assertEquals(footerIndex, projection.lazyIndexOfKey(footer.key))
        assertEquals(CHAT_ACTIVE_TAIL_KEY, projection.lazyKeyAt(projection.bodyItems.size))
        assertEquals(projection.bodyItems.size, projection.lazyIndexOfKey(CHAT_ACTIVE_TAIL_KEY))
        assertEquals(projection.items.size + 1, projection.expectedLazyItemCount)
        assertEquals(-1, findSubAgentGroupMessageIndex(projection, "missing"))
    }

    @Test
    fun chunkedAnswerKeepsItsFirstBodyTargetBesideAnAliasedUserNotification() {
        val source = message("chunk-source", MessageRole.USER, 10)
        val answer = message("long-answer", MessageRole.ASSISTANT, 30,
            (1..60).joinToString("\n\n") { "Paragraph $it " + "content ".repeat(20) })
            .copy(reasoning = "Public reasoning summary")
        val turn = turnKeyOf(source.id)

        val rendered = render(listOf(source, answer), listOf(userEvent("chunk-user-event", source.id, 10)),
            turnOverrides = mapOf(turn to true))
        val projection = projectSubAgentGroup(rendered, "parent")
        val chunks = rendered.filter { it.contentType == "assistant-chunk" }

        assertTrue(chunks.size > 1)
        assertEquals(answer.content, chunks.joinToString("") { it.slice.orEmpty() })
        assertEquals("long-answer#chunk0", rendered[findChatMessageIndex(rendered, answer.id)].key)
        assertEquals("long-answer#chunk0", projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, answer.id)))
        assertEquals("chat-notification:chunk-user-event", projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, source.id)))
        assertEquals(rendered.size, rendered.map { it.key }.toSet().size)
    }

    @Test
    fun exactLazyKeyWinsOverAnEarlierNotificationAlias() {
        val source = message("exact-key", MessageRole.USER, 10)
        val notice = render(listOf(source), listOf(userEvent("key-event", source.id, 10))).single()
        val exact = buildChatItems(listOf(source)).single()
        val items = listOf(notice, exact)

        assertEquals(setOf(source.id), notice.navigationMessageIds)
        assertEquals(1, findChatMessageIndex(items, source.id))
        val projection = projectSubAgentGroup(items, "parent")
        assertEquals(1, findSubAgentGroupMessageIndex(projection, source.id))
        assertEquals(exact.key, projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, source.id)))
        assertEquals(0, findChatMessageIndex(items, notice.key))
    }

    @Test
    fun reasoningCannotStealAnAliasedUserOrTheActualAssistantBodyTarget() {
        val root = message("reasoning-root", MessageRole.USER, 10)
        val event = userEvent("reasoning-user-event", "reasoning-carrier", 20)
        val source = backgroundCarrier("reasoning-carrier", 20, event.entry.notification)
        val answer = message("answer-with-reasoning", MessageRole.ASSISTANT, 30).copy(reasoning = "Thinking summary")
        val rendered = render(listOf(root, source, answer), listOf(event), mapOf(turnKeyOf(root.id) to true))
        val reasoning = rendered.single { it.contentType == "reasoning" }.copy(navigationMessageIds = setOf(source.id))
        val reordered = listOf(reasoning) + rendered.filterNot { it.key == reasoning.key }

        assertEquals("chat-notification:reasoning-user-event", reordered[findChatMessageIndex(reordered, source.id)].key)
        assertEquals(answer.id, reordered[findChatMessageIndex(reordered, answer.id)].key)
        assertEquals(-1, findChatMessageIndex(listOf(reasoning), source.id))
        assertEquals(-1, findChatMessageIndex(listOf(reasoning), answer.id))
        assertEquals(0, findChatMessageIndex(reordered, reasoning.key))
        val projection = projectSubAgentGroup(reordered, "parent")
        assertEquals("chat-notification:reasoning-user-event", projection.lazyKeyAt(findSubAgentGroupMessageIndex(projection, source.id)))
    }

    @Test
    fun markerIndexDoesNotRetreatFromAUserAliasToItsOriginalTurnRoot() {
        val root = message("marker-root", MessageRole.USER, 10)
        val event = userEvent("marker-supplement", "marker-carrier", 20)
        val source = backgroundCarrier("marker-carrier", 20, event.entry.notification)
        val answer = message("marker-answer", MessageRole.ASSISTANT, 30)
        val turn = turnKeyOf(root.id)
        val projection = projectSubAgentGroup(
            render(listOf(root, source, answer), listOf(event), activeTurnKey = turn), "parent", activeTurnKey = turn
        )
        val markers = listOf(
            ChatNavigationMarker(root.id, 10, "Root"),
            ChatNavigationMarker(source.id, 20, "Supplement")
        )

        val indices = chatNavigationMarkerIndices(markers, projection)

        assertEquals(listOf(root.id, "chat-notification:marker-supplement", answer.id), projection.bodyItems.map { it.key })
        assertEquals(setOf(source.id), projection.bodyItems[1].navigationMessageIds)
        assertEquals(turn, projection.bodyItems.last().chatTurnKey)
        assertArrayEquals(intArrayOf(0, 1, 1, 1), indices)
        assertEquals(CHAT_ACTIVE_TAIL_KEY, projection.lazyKeyAt(indices.lastIndex))
    }

    @Test
    fun sameTimestampMarkersAdvanceInBodyOrderAndTheActiveSlotInheritsTheLastIndex() {
        val first = message("z-first-marker", MessageRole.USER, 100)
        val second = message("a-second-marker", MessageRole.USER, 100)
        val answer = message("same-time-answer", MessageRole.ASSISTANT, 100)
        val projection = projectSubAgentGroup(render(listOf(first, second, answer)), "parent")
        val markers = listOf(
            ChatNavigationMarker(first.id, 100, "First"),
            ChatNavigationMarker(second.id, 100, "Second")
        )

        val indices = chatNavigationMarkerIndices(markers, projection)

        assertEquals(listOf(first.id, second.id, answer.id), projection.bodyItems.map { it.key })
        assertArrayEquals(intArrayOf(0, 1, 1, 1), indices)
        assertEquals(projection.expectedLazyItemCount, indices.size)
        assertEquals(CHAT_ACTIVE_TAIL_KEY, projection.lazyKeyAt(projection.bodyItems.size))
        assertEquals(1, indices[projection.bodyItems.size])

        val leadingAnswer = message("A1", MessageRole.ASSISTANT, 100)
        val nextUser = message("U2", MessageRole.USER, 100)
        val leadingProjection = projectSubAgentGroup(render(listOf(leadingAnswer, nextUser)), "parent")
        val fullMarkers = listOf(
            ChatNavigationMarker("U0", 50, "Earlier"),
            ChatNavigationMarker("U1", 100, "Unloaded turn root"),
            ChatNavigationMarker(nextUser.id, 100, "Next turn")
        )

        val leadingIndices = chatNavigationMarkerIndices(fullMarkers, leadingProjection)

        assertEquals(listOf(leadingAnswer.id, nextUser.id), leadingProjection.bodyItems.map { it.key })
        assertEquals(leadingHeadKey(leadingAnswer), leadingProjection.bodyItems.first().chatTurnKey)
        assertFalse(leadingProjection.items.any { it.message.id == "U1" })
        assertArrayEquals(intArrayOf(1, 2, 2), leadingIndices)
        assertEquals(CHAT_ACTIVE_TAIL_KEY, leadingProjection.lazyKeyAt(leadingIndices.lastIndex))
    }

    @Test
    fun leadingPageWithoutAUserRowStartsAtItsTimestampPredecessor() {
        val middle = message("leading-middle", MessageRole.ASSISTANT, 350)
        val tool = message("leading-tool", MessageRole.TOOL, 360)
        val answer = message("leading-answer", MessageRole.ASSISTANT, 400)
        val head = leadingHeadKey(answer)
        val projection = projectSubAgentGroup(
            render(listOf(middle, tool, answer), turnOverrides = mapOf(head to true)), "parent"
        )
        val markers = listOf(
            ChatNavigationMarker("unloaded-earlier-user", 100, "Earlier"),
            ChatNavigationMarker("unloaded-current-user", 200, "Current"),
            ChatNavigationMarker("not-yet-visible-user", 500, "Future")
        )

        val indices = chatNavigationMarkerIndices(markers, projection)

        assertEquals(listOf("$head#header", middle.id, tool.id, answer.id), projection.bodyItems.map { it.key })
        assertTrue(projection.items.none { it.message.role == MessageRole.USER })
        assertTrue(projection.items.all { it.navigationMessageIds.isEmpty() })
        assertTrue(projection.items.all { it.chatTurnKey == head })
        assertArrayEquals(intArrayOf(1, 1, 1, 1, 1), indices)
        assertEquals(CHAT_ACTIVE_TAIL_KEY, projection.lazyKeyAt(indices.lastIndex))
    }

    private fun projectMessageRows(
        messages: List<AgentUIMessage>,
        events: List<ChatNotificationTimelineEvent>
    ): List<ChatRenderItem> = projectChatNotificationItems(
        messages.map { ChatRenderItem(it, it.id, it.role.name) }, messages, events, emptyList(), emptyMap()
    )

    private fun render(
        messages: List<AgentUIMessage>,
        events: List<ChatNotificationTimelineEvent> = emptyList(),
        turnOverrides: Map<String, Boolean> = emptyMap(),
        activeTurnKey: String? = null
    ): List<ChatRenderItem> = flattenChatProcesses(projectChatNotificationItems(
        buildChatItems(messages, turnOverrides, activeTurnKey), messages, events, emptyList(), emptyMap()
    ))

    private fun userEvent(
        id: String,
        sourceMessageId: String?,
        timestamp: Long,
        body: String = "User supplement"
    ) = ChatNotificationTimelineEvent(
        AgentNotificationTimelineEntry(timestamp, timestamp, PendingNotification(
            AgentNotificationKind.USER_MESSAGE, "request-$id", "", NotificationOutcome.COMPLETED,
            message = body, eventId = id
        )), sourceMessageId
    )

    private fun legacyUserCarrier(id: String, timestamp: Long, notification: PendingNotification): AgentUIMessage {
        val formatted = AgentNotificationFormatter.buildMessage(listOf(notification, PendingNotification(
            AgentNotificationKind.BACKGROUND_TASK, "fixture-terminal", "Carrier", NotificationOutcome.COMPLETED,
            exitCode = 0, eventId = "${notification.eventId}-fixture-envelope"
        )))
        val block = checkNotNull(Regex("<user-message>.*?</user-message>", RegexOption.DOT_MATCHES_ALL)
            .find(formatted)).value
        return message(id, MessageRole.USER, timestamp, "$BACKGROUND_NOTIFICATION_PREFIX\n$block")
            .copy(isBackgroundNotification = true)
    }

    private fun backgroundCarrier(id: String, timestamp: Long, notification: PendingNotification) =
        message(id, MessageRole.USER, timestamp, DefaultAgentEventInjector().inject("", listOf(notification)))
            .copy(isBackgroundNotification = true)

    private fun message(id: String, role: MessageRole, timestamp: Long, content: String = "Body $id") =
        AgentUIMessage(id, role, content, timestamp)
}
