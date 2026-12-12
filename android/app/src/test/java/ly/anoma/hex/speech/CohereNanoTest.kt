package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CohereNanoTest {
    private fun opts(
        choice: SpeechModelChoice = SpeechModelChoice.CohereNanoQ4,
        spoken: DictationLanguage = DictationLanguage.Spanish,
        translate: Boolean = false,
        candidates: List<DictationLanguage> = emptyList(),
    ) = SpeechOptions(
        style = Style.Polished,
        spoken = spoken,
        clean = true,
        translate = translate,
        candidates = candidates,
        modelChoice = choice,
    )

    @Test fun routesSupportedLanguagesToCohere() {
        assertEquals(Engine.Cohere, engineFor(opts(spoken = DictationLanguage.Spanish)))
        assertEquals(Engine.Cohere, engineFor(opts(spoken = DictationLanguage.English)))
        assertEquals(Engine.Cohere, engineFor(opts(spoken = DictationLanguage.French)))
        assertEquals(Engine.Cohere, engineFor(opts(
            candidates = listOf(DictationLanguage.Spanish, DictationLanguage.English)
        )))
    }

    @Test fun fallsBackToWhisperForUnsupportedLanguagesOrTranslation() {
        assertEquals(Engine.Standard, engineFor(opts(spoken = DictationLanguage.Norwegian)))
        assertEquals(Engine.Standard, engineFor(opts(spoken = DictationLanguage.Russian)))
        assertEquals(Engine.Standard, engineFor(opts(spoken = DictationLanguage.Spanish, translate = true)))
        assertEquals(Engine.Standard, engineFor(opts(choice = SpeechModelChoice.WhisperSmall)))
    }

    @Test fun transcribeRunsCohereAndFallsBackOnMissingFile() {
        val ok = transcribe(
            Engine.Cohere, ShortArray(160), 160, { false },
            english = { _, _ -> EnglishResult.Failed },
            standard = { _, _ -> "whisper" },
            cohere = { _, _ -> EnglishResult.Text("cohere hola") },
        )
        assertEquals(Decoded("cohere hola", RanOn.Cohere), ok)

        val fallback = transcribe(
            Engine.Cohere, ShortArray(160), 160, { false },
            english = { _, _ -> EnglishResult.Failed },
            standard = { _, _ -> "whisper fallback" },
            cohere = { _, _ -> EnglishResult.Unavailable(Unready.NoFile) },
        )
        assertEquals(Decoded("whisper fallback", RanOn.NoFile), fallback)
    }

    @Test fun modelStoresHaveExpectedSizes() {
        assertTrue(ModelStore.cohereQ4.megabytes in 330..340)
        assertTrue(ModelStore.cohereQ5.megabytes in 380..390)
        assertTrue(ModelStore.cohereQ8.megabytes in 520..535)
    }
}
