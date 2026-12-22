package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class BarterTest {
    private final Barter barter = new Barter();
    private final Point pose = new Point(.5,70,.5);
    private final Scene.Contact trader = new Scene.Contact(12,"piglin",pose.plus(1,0,0),false,false,null);
    private final Policy goal = policy("ender_pearl",Set.of());
    private static Policy policy(String item,Set<String> limits) {
        return new Policy(1,List.of(new Policy.Goal(Policy.Want.STOCK,item,7,null,99)),limits,
            Map.of("gold_ingot",3),Map.of());
    }
    private Scene see(int tick,int hit,int gold,int pearls,Scene.Contact... contacts) {
        return new Scene(tick,1,1,"minecraft:the_nether",pose,pose.plus(0,1.62,0),pose.cell(),0,0,
            true,false,false,false,false,false,false,20,20,
            Map.of("gold_ingot",gold,"ender_pearl",pearls),List.of(contacts),null,hit,List.of());
    }
    @Test void noOfferWithoutARecordedNeedAndDiscretionaryStock() {
        var scene = see(2,12,8,2,trader);
        assertNull(barter.consider(scene,policy("blaze_rod",Set.of())));
        assertNull(barter.consider(scene,policy("ender_pearl",Set.of("trade"))));
        assertNull(barter.consider(see(3,12,3,2,trader),goal));
        assertNull(barter.consider(see(4,12,8,7,trader),goal));
    }
    @Test void oneContactRequiresAConfirmedPaymentBeforeAnyOtherTrader() {
        var first = barter.consider(see(2,-1,8,1,trader),goal);
        assertEquals(Frame.Action.NONE,first.action());
        assertNull(first.move());
        var offer = barter.consider(see(3,12,8,1,trader),goal);
        assertEquals(Frame.Action.USE,offer.action());
        assertEquals(12,offer.entity());
        assertEquals("gold_ingot",offer.item());
        var other = new Scene.Contact(13,"piglin",pose.plus(1,0,1),false,false,null);
        assertNull(barter.consider(see(4,13,8,1,other),goal));
        assertNull(barter.consider(see(210,13,8,1,other),goal));
        assertNull(barter.consider(see(211,12,7,1,trader),goal));
        assertEquals(Frame.Action.USE,barter.consider(see(212,13,7,1,other),goal).action());
    }
    @Test void declineAnUnsafeOrIrrelevantContact() {
        for (String id : List.of("piglin_baby","piglin_brute","piglin_admiring","zombified_piglin"))
            assertNull(barter.consider(see(2,12,8,2,new Scene.Contact(12,id,pose,false,false,null)),goal));
        assertNull(barter.consider(see(3,12,8,2,new Scene.Contact(12,"piglin",pose,true,true,null)),goal));
        assertNull(barter.consider(see(4,12,8,2,new Scene.Contact(12,"piglin",pose.plus(5,0,0),false,false,null)),goal));
        assertNull(barter.consider(see(5,12,8,2,trader,new Scene.Contact(7,"arrow",pose,false,true,null)),goal));
        assertNull(barter.consider(see(6,12,8,2,trader,new Scene.Contact(8,"item",pose,false,false,"ender_pearl")),goal));
    }
}
