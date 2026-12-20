package com.oskarro.oskarito.track;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.assertj.core.api.Assertions.assertThat;

/** Picking the right release artwork, and the drawn cover when nothing matches. */
class CoverFinderTest {

    @Test
    void searchUsesTheLeadArtistAndTheBareTitle() {
        assertThat(CoverFinder.mainArtist("Chamillionaire Ft. Krayzie Bone X Gaddi, Hills (Us)")).isEqualTo("Chamillionaire");
        assertThat(CoverFinder.mainArtist("Zenek & Akcent")).isEqualTo("Zenek");
        assertThat(CoverFinder.cleanTitle("Ridin' (Reell & Twist Sound Blend)")).isEqualTo("Ridin'");
    }

    @Test
    void onlyTheSameArtistAndAlmostTheSameTitleCount() {
        assertThat(match("Akcent", "Przez Twe Oczy Zielone", "Akcent", "Przez twe oczy zielone")).isTrue();
        assertThat(match("Chamillionaire", "Ridin'", "Chamillionaire", "Ridin")).isTrue();
        assertThat(match("Zenek Martyniuk", "Przez Twe Oczy Zielone", "Zenek", "Przez Twe Oczy Zielone (Remix)")).isTrue();
        assertThat(match("Fantastic", "Przez Twe Oczy Zielone", "Akcent", "Przez Twe Oczy Zielone")).isFalse();
        assertThat(match("Akcent", "Love Me Like You Do Tonight", "Akcent", "Love")).isFalse();
        assertThat(match("Akcent", "Kochana", "Akcent", "Przez Twe Oczy Zielone")).isFalse();
    }

    @Test
    void aDrawnCoverIsASquareInTheGenreColours() {
        Track track = Track.builder().artist("Ktoś Bardzo Nieznany").title("Numer, którego nie ma w żadnym katalogu muzyki")
                .genre("VIXA").build();
        BufferedImage image = CoverFinder.draw(track);
        assertThat(image.getWidth()).isEqualTo(image.getHeight());
        assertThat(CoverImages.jpeg(image).length).isLessThan(CoverImages.TARGET_BYTES + 1);
    }

    private static boolean match(String gotArtist, String gotTitle, String artist, String title) {
        return CoverFinder.matches(new CoverFinder.Candidate(CoverFinder.Source.DEEZER, gotArtist, gotTitle, "x"), artist, title);
    }
}
