package com.scivicslab.gpubroker.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.scivicslab.gpubroker.e2e.E2eWait;

@DisplayName("FanOut — one actor per item, answers in the items' order")
class FanOutTest {

    @Test
    @DisplayName("every answer arrives, in the order of the items, and the items wait side by side")
    void allAnswersArrive_inOrder_andRunTogether() {
        List<Integer> items = List.of(1, 2, 3, 4, 5);
        long start = System.nanoTime();

        List<Integer> results = FanOut.map("test", items, n -> {
            E2eWait.pause(300);   // five of these one after another would take 1500 ms
            return n * 10;
        });

        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(List.of(10, 20, 30, 40, 50), results);
        assertTrue(elapsedMs < 1000, "the five 300 ms waits overlapped, took " + elapsedMs + " ms");
    }

    @Test
    @DisplayName("when one item fails, the call fails with that exception as it was thrown")
    void oneFailure_isRethrownAsItWas() {
        IllegalStateException boom = assertThrows(IllegalStateException.class,
                () -> FanOut.map("test", List.of(1, 2, 3), n -> {
                    if (n == 2) {
                        throw new IllegalStateException("boom " + n);
                    }
                    return n;
                }));

        assertEquals("boom 2", boom.getMessage());
    }

    @Test
    @DisplayName("no items: an empty answer, at once")
    void noItems_emptyAnswer() {
        assertEquals(List.<Integer>of(), FanOut.map("test", List.<Integer>of(), n -> n));
    }
}
