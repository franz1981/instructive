package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class NotEntrantRuleTest {

    @Test
    void findsThePatchedEntryOfCodeMadeNotEntrant() {
        // C1's Base64Rec.run, replaced by C2: the nop at its entry is now b to a stub.
        Listing method = Listing.load("not-entrant-c1.tsv");
        List<NotEntrant> found = new NotEntrantRule().apply(method.code());
        assertEquals(1, found.size());
        assertEquals(Listing.BASE, found.get(0).entry().address());
        assertTrue(found.get(0).entry().text().startsWith("b 0x"), found.get(0).entry().text());
    }

    @Test
    void leavesEntrantCodeAlone() {
        // Static and virtual (an inline cache check, whose miss branches out of the method
        // just before the verified entry) methods, an OSR compilation, and x86 code.
        for (String listing : List.of("string-latin1.tsv", "slow-remainders.tsv", "linked-list-sum-osr.tsv",
                "megamorphic-call-jdk25.tsv", "interpreted-call-jdk25.tsv")) {
            assertEquals(List.of(), new NotEntrantRule().apply(Listing.load(listing).code()), listing);
        }
        for (String listing : List.of("hash-code.tsv", "megamorphic-call-jdk25.tsv", "list-add.tsv")) {
            Listing method = Architecture.X86.load(listing);
            assertEquals(List.of(), new NotEntrantRule().apply(method.code()), listing);
        }
    }
}
