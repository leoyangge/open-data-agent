package io.opendataagent.tools;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.opendataagent.model.entity.ReviewResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(MockitoExtension.class)
class ReviewToolTest {

    @Mock
    private OpenAIChatModel openAIChatModel;

    @Test
    void parsesValidAndWrappedJsonResponses() {
        ReviewTool tool = new ReviewTool(openAIChatModel);

        ReviewResult ok = tool.parseReviewResponse("{\"result\": true, \"reason\": \"ok\"}");
        assertTrue(Boolean.TRUE.equals(ok.getResult()));
        assertEquals("ok", ok.getReason());

        ReviewResult wrapped = tool.parseReviewResponse("审查结果如下：\n```json\n{\"result\": false, \"reason\": \"GROUP BY缺失\"}\n```");
        assertFalse(Boolean.TRUE.equals(wrapped.getResult()));
        assertEquals("GROUP BY缺失", wrapped.getReason());
    }

    @Test
    void rejectsMalformedOrMissingResultInsteadOfPassingSilently() {
        ReviewTool tool = new ReviewTool(openAIChatModel);

        ReviewResult garbage = tool.parseReviewResponse("SQL looks fine to me!");
        assertFalse(Boolean.TRUE.equals(garbage.getResult()));
        assertTrue(garbage.getReason().contains("拦截"));

        ReviewResult missingField = tool.parseReviewResponse("{\"reason\": \"ok\"}");
        assertFalse(Boolean.TRUE.equals(missingField.getResult()));
        assertTrue(missingField.getReason().contains("result"));
    }
}
