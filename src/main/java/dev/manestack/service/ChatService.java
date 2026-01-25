package dev.manestack.service;

import dev.manestack.dto.ChatMessageDTO;
import jakarta.inject.Singleton;
import jakarta.inject.Inject;
import org.jooq.DSLContext;
import static dev.manestack.jooq.generated.tables.PokerChatMessage.POKER_CHAT_MESSAGE;

import java.util.List;

@Singleton
public class ChatService {

    @Inject
    DSLContext dsl;

    public void saveMessage(ChatMessageDTO msg) {
        // Ensure tableId is null if 0 or not provided
        Long tableId = msg.getTableId();
        if (tableId == null || tableId == 0L) {
            tableId = null; // global chat or unknown table
        }

        dsl.insertInto(POKER_CHAT_MESSAGE)
           .set(POKER_CHAT_MESSAGE.TABLE_ID, tableId)
           .set(POKER_CHAT_MESSAGE.USER_ID, (int) msg.getUserId()) // cast primitive long to int
           .set(POKER_CHAT_MESSAGE.USERNAME, msg.getUsername())
           .set(POKER_CHAT_MESSAGE.MESSAGE, msg.getMessage())
           .set(POKER_CHAT_MESSAGE.CREATED_AT, msg.getCreatedAt())
           .execute();
    }

    public List<ChatMessageDTO> getRecentMessages(int limit) {
        return dsl.selectFrom(POKER_CHAT_MESSAGE)
                .orderBy(POKER_CHAT_MESSAGE.CREATED_AT.desc()) // newest first
                .limit(limit)
                .fetchInto(ChatMessageDTO.class)
                .stream()
                .sorted((a, b) -> a.getCreatedAt().compareTo(b.getCreatedAt())) // optional: oldest-to-newest display
                .toList();
    }

}
