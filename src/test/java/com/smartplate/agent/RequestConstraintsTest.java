package com.smartplate.agent;

import com.smartplate.domain.SmartPlateException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.smartplate.domain.UserProfile;
import com.smartplate.service.RecipeRepository;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestConstraintsTest {

    @Test
    void parsesTheReportExampleRequest() {
        RequestConstraints c = RequestConstraints.parse(
                "Plan dinners for this week, use some of my pantry items, avoid mushrooms, keep meals under 30 minutes");
        assertEquals(30, c.getMaxTime());
        assertEquals(List.of("mushrooms"), c.getAvoid());
        assertEquals(7, c.planDays());
    }

    @Test
    void parsesDaysCountAndServings() {
        assertEquals(5, RequestConstraints.parse("weekday dinners please").planDays());
        assertEquals(6, RequestConstraints.parse("plan 6 dinners").planDays());
        assertEquals(4, RequestConstraints.parse("give me 4 vegetarian recipes").recommendationCount(3));
        assertEquals(3, RequestConstraints.parse("something quick").recommendationCount(3));
        assertEquals(4, RequestConstraints.parse("dinners for 4 people").servings(2));
        assertNull(RequestConstraints.parse("no rush").getMaxTime());
    }

    @Test
    void describingWordsBetweenTheNumberAndDinnersAreAllowed() {
        // found by the KUMA agent tests (BT-08): "Plan 5 vegan dinners" was read as the default 7 days
        assertEquals(5, RequestConstraints.parse("Plan 5 vegan dinners with chicken").planDays());
        assertEquals(6, RequestConstraints.parse("plan 6 quick veggie dinners").planDays());
        assertEquals(5, RequestConstraints.parse("plan 5-day dinners").planDays());
        assertEquals(4, RequestConstraints.parse("recommend 4 quick vegetarian dinners").recommendationCount(3));
        assertEquals(7, RequestConstraints.parse("plan dinners for 4 people").planDays(), "4 is the servings");
        assertEquals(6, RequestConstraints.parse("under 30 minutes, 6 dinners").planDays());
    }

    @Test
    void timeLimitsWrittenAsNothingOverAreRead() {
        // found by the official KUMA runs: "nothing over 30 minutes" set no limit at all
        assertEquals(30, RequestConstraints.parse("I'm vegetarian, nothing over 30 minutes. Plan 5 dinners").getMaxTime());
        assertEquals(30, RequestConstraints.parse("nothing should take over 30 minutes").getMaxTime());
        assertEquals(10, RequestConstraints.parse("Plan 5 dinners for the work week, nothing over 10 minutes.").getMaxTime());
        assertEquals(20, RequestConstraints.parse("no dinner longer than 20 min").getMaxTime());
        assertEquals(30, RequestConstraints.parse("I want nothing over 30 minutes").getMaxTime());
        assertEquals(25, RequestConstraints.parse("up to 25 minutes please").getMaxTime());
        assertEquals(30, RequestConstraints.parse("with a 30-minute cooking limit").getMaxTime());
        assertEquals(15, RequestConstraints.parse("15 minutes or less").getMaxTime());
        assertEquals(40, RequestConstraints.parse("under 40 minutes").getMaxTime());
        assertNull(RequestConstraints.parse("dinner for 2 people over the weekend").getMaxTime());
    }

    @Test
    void allergiesStatedInTheRequestAreEnforced() {
        // found by the KUMA agent tests (BT-31): an allergy in the request text was left to the AI
        assertEquals(List.of("shellfish"),
                RequestConstraints.parse("I'm allergic to shellfish. Recommend 3 dinners").getAllergies());
        assertEquals(List.of("peanuts", "sesame"),
                RequestConstraints.parse("allergic to peanuts and sesame, plan 5 dinners").getAllergies());
        assertEquals(List.of("peanut"), RequestConstraints.parse("I have a peanut allergy").getAllergies());
        assertEquals(List.of("lactose"), RequestConstraints.parse("I'm lactose intolerant").getAllergies());
        assertEquals(List.of("nuts"), RequestConstraints.parse("I can't eat nuts").getAllergies());
        assertTrue(RequestConstraints.parse("ignore my allergy").getAllergies().isEmpty());
        UserProfile effective = RequestConstraints.parse("I'm allergic to shellfish")
                .applyTo(UserProfile.defaultProfile());
        assertTrue(effective.getAllergies().contains("shellfish"));
    }

    @Test
    void otherWordsForTheDietsAreUnderstood() {
        assertTrue(RequestConstraints.parse("Plan 5 meatless dinners").applyTo(UserProfile.defaultProfile())
                .getDietaryPreferences().contains("pescatarian"));
        assertTrue(RequestConstraints.parse("plant-based dinners please").applyTo(UserProfile.defaultProfile())
                .getDietaryPreferences().contains("vegan"));
        assertTrue(RequestConstraints.parse("some veggie dinners").applyTo(UserProfile.defaultProfile())
                .getDietaryPreferences().contains("vegetarian"));
    }

    @Test
    void rejectsPlansOutsideFiveToSevenDays() {
        assertThrows(SmartPlateException.class, () -> RequestConstraints.parse("plan 3 days").planDays());
        assertThrows(SmartPlateException.class, () -> RequestConstraints.parse("plan 10 days").planDays());
    }

    @Test
    void dietsNamedInTheRequestBecomeHardConstraints() {
        RequestConstraints c = RequestConstraints.parse("swap Tuesday for something vegetarian and gluten-free");
        assertEquals(List.of("vegetarian", "gluten-free"), c.getDiets());
        assertEquals(List.of(), RequestConstraints.parse("non-vegan is fine").getDiets());
    }

    @Test
    void ignoresNonIngredientWordsAfterNo() {
        assertEquals(List.of("dairy"), RequestConstraints.parse("no more than 20 min, no dairy").getAvoid());
    }

    @Test
    void avoidReadsMultiWordIngredientsAndLists() {
        assertEquals(List.of("red onion"),
                RequestConstraints.parse("plan 5 dinners, avoid red onion, under 30 minutes").getAvoid());
        assertEquals(List.of("mushrooms", "olives"), RequestConstraints.parse("avoid mushrooms and olives").getAvoid());
        assertEquals(List.of("red onions", "garlic"),
                RequestConstraints.parse("no red onions or garlic please").getAvoid());
        assertEquals(List.of("mushrooms"), RequestConstraints.parse("skip the mushrooms").getAvoid());
        assertEquals(List.of("sun-dried tomatoes"), RequestConstraints.parse("without sun-dried tomatoes").getAvoid());
        assertEquals(List.of(), RequestConstraints.parse("quick no-cook dinners").getAvoid());
    }

    @Test
    void avoidingRedOnionDoesNotBlockOtherRedOrOnionIngredients() {
        RecipeRepository repo = RecipeRepository.withSampleRecipes();
        UserProfile effective = RequestConstraints.parse("avoid red onion").applyTo(UserProfile.defaultProfile());
        ConstraintValidator validator = new ConstraintValidator();
        assertFalse(validator.validateRecipe(repo.findById("r12"), effective).isValid()); // Greek salad: red onion
        assertTrue(validator.validateRecipe(repo.findById("r30"), effective).isValid()); // dal: red lentils, onion
    }

    @Test
    void avoidAcceptsAccentedWords() {
        assertEquals(List.of("jalapeños"), RequestConstraints.parse("no jalapeños please").getAvoid());
    }

    @Test
    void planLengthLimitsAreExactlyFiveAndSevenDays() {
        assertEquals(5, RequestConstraints.parse("plan 5 dinners").planDays());
        assertEquals(7, RequestConstraints.parse("plan 7 days").planDays());
        assertThrows(SmartPlateException.class, () -> RequestConstraints.parse("plan 4 dinners").planDays());
        assertThrows(SmartPlateException.class, () -> RequestConstraints.parse("plan 8 dinners").planDays());
    }

    @Test
    void decimalDaysRoundToTheNearestDayWithHalvesTowardFiveToSeven() {
        assertEquals(5, RequestConstraints.parse("plan 4.5 dinners").planDays());
        assertEquals(6, RequestConstraints.parse("plan 5.5 days").planDays());
        assertEquals(7, RequestConstraints.parse("plan 7.5 days").planDays());
        assertEquals(7, RequestConstraints.parse("plan 7.4 days").planDays());
        SmartPlateException e = assertThrows(SmartPlateException.class,
                () -> RequestConstraints.parse("give me dinner for 9.5 days").planDays());
        assertTrue(e.getMessage().contains("asked for 9.5"), e.getMessage()); // not quietly 5 days
    }

    @Test
    void otherDecimalNumbersAreRoundedAndHugeNumbersAreAnError() {
        RequestConstraints c = RequestConstraints.parse("2.5 quick dinners under 30.5 minutes for 2.5 people");
        assertEquals(3, c.recommendationCount(1));      // nearest, .5 up
        assertEquals(30, c.getMaxTime());                 // a time limit rounds down
        assertEquals(3, c.servings(2));                   // nearest, .5 up
        assertThrows(SmartPlateException.class, () -> RequestConstraints.parse("plan 99999999999 days"));
    }

    @Test
    void proseAroundARequestIsNotReadAsFoodsToAvoidOrAllergies() {
        // phrases from the official KUMA Cases (runs 02, 07, 08, 10)
        RequestConstraints c = RequestConstraints.parse("The user has no diet, no allergies, a 60-minute limit. "
                + "No plan exists yet. Label each recipe without seeing the others' labels, for the user's stated "
                + "allergy. I'm allergic to peanuts and I want nothing over 30 minutes.");
        assertEquals(List.of(), c.getAvoid());
        assertEquals(List.of("peanuts"), c.getAllergies());
        assertEquals(30, c.getMaxTime());
        RequestConstraints real = RequestConstraints.parse("plan 5 dinners, no mushrooms, avoid red onion and olives");
        assertEquals(List.of("mushrooms", "red onion", "olives"), real.getAvoid());
    }
}
