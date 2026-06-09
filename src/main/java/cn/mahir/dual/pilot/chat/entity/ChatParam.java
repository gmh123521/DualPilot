package cn.mahir.dual.pilot.chat.entity;

import cn.mahir.dual.pilot.ai.model.IntentRecognitionResult;

public record ChatParam(String userId, String conversationId, String messageId,String content,String assistantMessageId,
                        IntentRecognitionResult intentRecognitionResult) {
}
