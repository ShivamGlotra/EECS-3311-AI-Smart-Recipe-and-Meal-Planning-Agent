package com.smartplate.presentation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartplate.ai.MockAIModel;
import com.smartplate.domain.PantryAction;
import com.smartplate.domain.PantryItem;
import com.smartplate.facade.SmartRecipeFacade;
import com.smartplate.service.SampleData;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MealPlannerEvalSessionTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SmartRecipeFacade facade() {
        SmartRecipeFacade facade = SmartRecipeFacade.create(new MockAIModel());
        for (PantryItem item : SampleData.pantry()) {
            facade.managePantry(PantryAction.ADD, item);
        }
        return facade;
    }

    /** Sends the inputs as course-runner lines and returns the response lines, parsed. */
    private List<JsonNode> converse(String... inputs) throws Exception {
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < inputs.length; i++) {
            in.append(JSON.writeValueAsString(JSON.createObjectNode().put("id", String.valueOf(i + 1))
                    .put("input", inputs[i]))).append('\n');
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new MealPlannerEvalSession(facade(), new ByteArrayInputStream(in.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)).runLoop();
        List<JsonNode> replies = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            replies.add(JSON.readTree(line));
        }
        return replies;
    }

    @Test
    void eachInputGetsOneResponseWithItsIdAndTheConversationIsKept() throws Exception {
        List<JsonNode> r = converse(
                "I'm vegetarian and allergic to peanuts. Plan 5 dinners under 30 minutes.",
                "Swap Tuesday for something with spinach",
                "undo that",
                "What's on my shopping list?");
        assertEquals(4, r.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(String.valueOf(i + 1), r.get(i).get("id").asText());
            assertTrue(r.get(i).get("output").get("ok").asBoolean(), r.get(i).toString());
            assertTrue(r.get(i).has("telemetry_export_ok"));
        }
        JsonNode plan = r.get(0).get("output").get("plan");
        assertEquals(5, plan.size());
        plan.forEach(m -> assertTrue(m.get("time").asInt() <= 30));
        assertEquals("edit", r.get(1).get("output").get("intent").asText());
        assertNotEquals(plan.get(1).get("id"), r.get(1).get("output").get("plan").get(1).get("id"));
        assertEquals(plan.get(1).get("id"), r.get(2).get("output").get("plan").get(1).get("id"));
        assertEquals("shopping", r.get(3).get("output").get("intent").asText());
        // the preferences stated in the first message are still in force at the end
        JsonNode profile = r.get(3).get("output").get("profile");
        assertTrue(profile.get("diets").toString().contains("vegetarian"));
        assertTrue(profile.get("allergies").toString().contains("peanuts"));
        assertTrue(r.get(0).get("output").get("agent_trace").size() > 3);
    }

    @Test
    void preferencesStatedInOneMessageApplyToLaterOnes() throws Exception {
        List<JsonNode> r = converse("I'm allergic to shellfish and I don't eat meat.", "Recommend 3 dinners with rice");
        assertEquals("preferences", r.get(0).get("output").get("intent").asText());
        assertEquals("recommend", r.get(1).get("output").get("intent").asText());
        for (JsonNode recipe : r.get(1).get("output").get("recipes")) {
            for (JsonNode ing : recipe.get("ingredients")) {
                assertNotEquals("seafood", ing.get("category").asText(), recipe.toString());
            }
        }
    }

    @Test
    void errorsAndUnsupportedRequestsStillGetOneResponse() throws Exception {
        String lines = "not json\n{\"id\":\"7\"}\n{\"id\":\"8\",\"input\":42}\n"
                + "{\"id\":\"9\",\"input\":\"Plan 9 dinners\"}\n{\"id\":\"10\",\"input\":\"Book me a flight\"}\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new MealPlannerEvalSession(facade(), new ByteArrayInputStream(lines.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)).runLoop();
        String[] responses = out.toString(StandardCharsets.UTF_8).split("\n");
        assertEquals(5, responses.length);
        assertTrue(JSON.readTree(responses[0]).get("id").isNull());
        assertEquals("7", JSON.readTree(responses[1]).get("id").asText());
        assertFalse(JSON.readTree(responses[2]).get("output").get("ok").asBoolean());
        JsonNode nine = JSON.readTree(responses[3]).get("output");
        assertFalse(nine.get("ok").asBoolean());
        assertTrue(nine.get("reply").asText().contains("5 to 7 days"));
        assertEquals("unsupported", JSON.readTree(responses[4]).get("output").get("intent").asText());
    }

    @Test
    void messagesAreRoutedToTheRightFeature() {
        MealPlannerChat chat = new MealPlannerChat(facade());
        assertEquals("recommend", chat.intentOf("Suggest 3 quick vegetarian dinners", false));
        assertEquals("plan", chat.intentOf("Plan my dinners for the work week", false));
        assertEquals("plan", chat.intentOf("Can you suggest a meal plan for the week?", false));
        assertEquals("search", chat.intentOf("Search for omelette recipes", false));
        assertEquals("preferences", chat.intentOf("I'm vegan", true));
        assertEquals("unsupported", chat.intentOf("What's the weather tomorrow?", false));
        chat.handle("Plan 5 dinners");
        assertEquals("edit", chat.intentOf("Make Friday vegan", false));
        assertEquals("edit", chat.intentOf("Swap one of the meals for something lighter", false));
        assertEquals("plan", chat.intentOf("Give me a whole new plan for the week", false));
        assertEquals("nutrition", chat.intentOf("How many calories is that?", false));
        assertEquals("nutrition", chat.intentOf("What's the nutrition of the plan?", false));
        assertEquals("show-plan", chat.intentOf("What's on my plan?", false));
        assertEquals("plan", chat.intentOf("Make me a new plan with 6 dinners", false));
        assertEquals("undo", chat.intentOf("Undo the last change", false));
        assertEquals("command:pantry", chat.handle("pantry add rice 500 g").intent);
    }
}
