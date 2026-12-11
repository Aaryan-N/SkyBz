package dev.skybz.client.exec;

import dev.skybz.client.config.ClientConfig;
import dev.skybz.client.exec.StaffCheck.Kind;
import dev.skybz.client.exec.StaffCheck.Snapshot;



import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StaffCheckTest {
    static final Set<Kind> ALL=EnumSet.allOf(Kind.class);
    static final int FLOOR_ONLY=0;
    static final int CAGE=StaffCheck.bit(1,0,0)|StaffCheck.bit(-1,0,0)|StaffCheck.bit(0,0,1)|StaffCheck.bit(0,0,-1)
            |StaffCheck.bit(1,1,0)|StaffCheck.bit(-1,1,0)|StaffCheck.bit(0,1,1)|StaffCheck.bit(0,1,-1)|StaffCheck.bit(0,2,0);

    static Snapshot at(double x,double y,double z){return moving(x,y,z,0,0,0,0.1);}
    static Snapshot moving(double x,double y,double z,double vx,double vy,double vz,double speed){
        return new Snapshot("island",x,y,z,vx,vy,vz,speed,1.02,90f,10f,0,(int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z),FLOOR_ONLY,null,false,false);}
    static Snapshot with(Snapshot s,float yaw,float pitch,int slot,int solid,String screen,boolean own){
        return new Snapshot(s.world(),s.x(),s.y(),s.z(),s.vx(),s.vy(),s.vz(),s.speed(),s.rise(),yaw,pitch,slot,s.blockX(),s.blockY(),s.blockZ(),solid,screen,own,s.settling());
    }

    /** Baseline first, then one later tick; returns what that tick reports. */
    static Kind after(Snapshot before,Snapshot now){
        var check=new StaffCheck();
        assertNull(check.tick(before,false,10_000,ALL),"the first tick is only a baseline");
        return check.tick(now,false,10_050,ALL);
    }

    @Test void quietTicksReportNothing(){
        var s=at(0.5,64,0.5);
        assertNull(after(s,s));
        // Walking and falling are ordinary movement.
        assertNull(after(s,at(0.8,64,0.5)));
        assertNull(after(s,at(0.5,60.5,0.5)));
    }

    @Test void teleportIsSeen(){
        var s=at(0.5,64,0.5);
        assertEquals(Kind.TELEPORT,after(s,at(3.5,64,0.5)));
        assertEquals(Kind.TELEPORT,after(s,at(0.5,66,0.5)));
        assertEquals(Kind.TELEPORT,after(s,at(0.5,65.5,0.5)),"more than a jump and a step-up");
        assertEquals(Kind.TELEPORT,after(s,at(0.5,50,0.5)));
        var hub=new Snapshot("hub",0.5,64,0.5,0,0,0,0.1,1.02,90f,10f,0,0,64,0,FLOOR_ONLY,null,false,false);
        assertEquals(Kind.TELEPORT,after(s,hub),"a world change counts as being moved");
    }

    @Test void fastMovementIsNotATeleport(){
        // 500 Speed sprinting (attribute 0.65) at full pace: a sprint-jump covers about 1.6 blocks in one tick.
        var fast=moving(0.5,64,0.5,0.76,0,0,0.65);
        assertNull(after(fast,at(2.1,64.4,0.5)),"Anti-AFK's sprint-jump at high SkyBlock speed");
        assertEquals(Kind.TELEPORT,after(fast,at(6.5,64,0.5)),"still further than that speed explains");
        // A jump pad or launch sets a big upward velocity first.
        assertNull(after(moving(0.5,64,0.5,0,2.5,0,0.1),at(0.5,66.4,0.5)));
    }

    @Test void aTeleportSaysWhatWasMeasured(){
        var check=new StaffCheck();
        check.tick(moving(0.5,64,0.5,0,-2.87,0,0.336),false,10_000,ALL);
        // A void reset after falling: the server puts the player back far above.
        assertEquals(Kind.TELEPORT,check.tick(at(5.94,175.52,0.5),false,10_050,ALL));
        assertTrue(check.detail().startsWith("moved 5.44 sideways"),check.detail());
        var hub=new Snapshot("hub",0.5,64,0.5,0,0,0,0.1,1.02,90f,10f,0,0,64,0,FLOOR_ONLY,null,false,false);
        check.tick(at(0.5,64,0.5),false,10_100,ALL);
        assertEquals(Kind.TELEPORT,check.tick(hub,false,10_150,ALL));
        assertEquals("world changed",check.detail());
    }

    @Test void jumpingOntoABlockIsNotATeleport(){
        // From a real log: a jump into a block edge rose 0.42 + 0.6 in one tick.
        var s=moving(0.5,64,0.5,0.11,-0.08,0,0.336);
        assertNull(after(s,at(0.61,65.02,0.5)));
        var boosted=new Snapshot("island",0.5,64,0.5,0,-0.08,0,0.1,1.42,90f,10f,0,0,64,0,FLOOR_ONLY,null,false,false);
        assertNull(after(boosted,at(0.5,65.4,0.5)),"Jump Boost raises the limit");
    }

    @Test void joiningAWorldSettlesFirst(){
        // From a real log: logging back in, the server moved the player 12 blocks across and 75 up from the placeholder.
        var s=at(0.5,64,0.5);
        var placed=new Snapshot("island",12.68,139,0.5,0,0,0,0.1,1.02,90f,10f,0,12,139,0,FLOOR_ONLY,null,false,true);
        assertNull(after(s,placed));
        var hub=new Snapshot("hub",0.5,64,0.5,0,0,0,0.1,1.02,90f,10f,0,0,64,0,FLOOR_ONLY,null,false,true);
        assertEquals(Kind.TELEPORT,after(s,hub),"a world change still counts while settling");
    }

    @Test void anAnnouncedTransferIsNotAStaffCheck(){
        // From a real log: "Evacuating to Hub..." then the Hub, with the camera turned, 0.6.x stopped everything.
        var check=new StaffCheck();var island=at(0.5,64,0.5);
        check.tick(island,false,10_000,ALL);
        check.expectTransfer(10_000);
        var hub=new Snapshot("hub",-2.5,70,-69.5,0,0,0,0.1,1.02,180f,0f,4,-3,70,-70,FLOOR_ONLY,null,false,true);
        assertNull(check.tick(hub,false,12_000,ALL),"the world changes during the transfer");
        // Arrival: the server still moves and turns the player for a moment.
        var placed=new Snapshot("hub",-2.5,72,-60.5,0,0,0,0.1,1.02,90f,0f,4,-3,72,-61,FLOOR_ONLY,null,false,false);
        assertNull(check.tick(placed,false,12_000+StaffCheck.ARRIVAL_MS-50,ALL));
        // After that, checks are back.
        assertNull(check.tick(placed,false,12_000+StaffCheck.ARRIVAL_MS,ALL));
        assertEquals(Kind.HOTBAR,check.tick(new Snapshot("hub",-2.5,72,-60.5,0,0,0,0.1,1.02,90f,0f,1,-3,72,-61,FLOOR_ONLY,null,false,false),false,12_000+StaffCheck.ARRIVAL_MS+50,ALL));
        // And an unannounced world change still counts.
        var other=new StaffCheck();
        other.tick(island,false,10_000,ALL);
        assertEquals(Kind.TELEPORT,other.tick(hub,false,10_050,ALL));
    }

    @Test void transferMessages(){
        assertTrue(StaffCheck.restartNotice("[Important] This server will restart soon: Scheduled Reboot"));
        assertFalse(StaffCheck.restartNotice("[31] ❤ [MVP++] someone: [Important] This server will restart soon: Game Update"),"a player repeating it");
        assertTrue(StaffCheck.evacuation("Evacuating to Hub..."));
        assertTrue(StaffCheck.sendingToServer("Sending to server mini39S..."));
        assertFalse(StaffCheck.evacuation("someone: Evacuating to Hub..."));
    }

    @Test void rotationWithoutTheMouseIsSeen(){
        var s=at(0.5,64,0.5);
        assertEquals(Kind.ROTATION,after(s,with(s,150f,10f,0,FLOOR_ONLY,null,false)));
        assertEquals(Kind.ROTATION,after(s,with(s,90f,-40f,0,FLOOR_ONLY,null,false)));
        assertNull(after(s,with(s,92f,11f,0,FLOOR_ONLY,null,false)),"tiny drift is not a check");
        // Yaw wraps: 179 -> -179 is a 2 degree turn.
        var edge=with(s,179f,0f,0,FLOOR_ONLY,null,false);
        assertNull(after(edge,with(edge,-179f,0f,0,FLOOR_ONLY,null,false)));
    }

    @Test void antiAfkGlancesAreExpected(){
        var check=new StaffCheck();var s=at(0.5,64,0.5);
        check.tick(s,false,10_000,ALL);
        check.expect(120f,5f);
        assertNull(check.tick(with(s,120f,5f,0,FLOOR_ONLY,null,false),false,10_050,ALL));
    }

    @Test void blockNextToThePlayerIsSeen(){
        var s=at(0.5,64,0.5);
        assertEquals(Kind.BLOCK,after(s,with(s,90f,10f,0,StaffCheck.bit(1,1,0),null,false)));
        // A block that was already there, or one removed, is not a check.
        var wall=with(s,90f,10f,0,StaffCheck.bit(1,1,0),null,false);
        assertNull(after(wall,wall));
        assertNull(after(wall,s));
    }

    @Test void blocksAroundANewSpotAreNotCompared(){
        var s=at(0.5,64,0.5);
        var next=with(at(1.5,64,0.5),90f,10f,0,StaffCheck.bit(1,0,0),null,false);
        assertNull(after(s,next),"stepping next to an existing wall is not a placed block");
    }

    @Test void cageIsSeenAndReportedBeforeTheTeleport(){
        var s=at(0.5,64,0.5);
        assertEquals(Kind.CAGE,after(s,with(s,90f,10f,0,CAGE,null,false)));
        var box=with(at(100.5,5,100.5),90f,10f,0,CAGE,null,false);
        assertEquals(Kind.CAGE,after(s,box));
        var check=new StaffCheck();
        check.tick(with(s,90f,10f,0,CAGE,null,false),false,0,ALL);
        assertNull(check.tick(with(s,90f,10f,0,CAGE,null,false),false,50,ALL),"already standing in a box when armed");
        assertTrue(StaffCheck.enclosed(CAGE));
        assertFalse(StaffCheck.enclosed(CAGE&~StaffCheck.bit(0,2,0)),"no ceiling is not a cage");
    }

    @Test void hotbarAndMenuAreSeen(){
        var s=at(0.5,64,0.5);
        assertEquals(Kind.HOTBAR,after(s,with(s,90f,10f,4,FLOOR_ONLY,null,false)));
        assertEquals(Kind.MENU,after(s,with(s,90f,10f,0,FLOOR_ONLY,"container:SkyBlock Menu",false)));
        assertNull(after(s,with(s,90f,10f,0,FLOOR_ONLY,"container:BIN Auction View",true)),"AutoBuy's own auction screen");
        var own=with(s,90f,10f,0,FLOOR_ONLY,"container:BIN Auction View",true);
        assertEquals(Kind.MENU,after(own,with(s,90f,10f,0,FLOOR_ONLY,"container:SkyBlock Menu",false)),"a menu forced over AutoBuy's auction");
        var menu=with(s,90f,10f,0,FLOOR_ONLY,"container:Chest",false);
        assertNull(after(menu,menu),"only a menu that newly opened");
    }

    @Test void playerInputExplainsEverythingForAWhile(){
        var check=new StaffCheck();var s=at(0.5,64,0.5);
        check.tick(s,true,10_000,ALL);
        assertNull(check.tick(at(40.5,64,0.5),false,10_050,ALL),"a typed /warp");
        var s2=at(40.5,64,0.5);
        assertNull(check.tick(with(s2,90f,10f,3,FLOOR_ONLY,null,false),false,12_000,ALL));
        assertEquals(Kind.HOTBAR,check.tick(with(s2,90f,10f,5,FLOOR_ONLY,null,false),false,10_000+StaffCheck.INPUT_GRACE_MS,ALL));
    }

    @Test void disabledChecksAndResetStayQuiet(){
        var check=new StaffCheck();var s=at(0.5,64,0.5);
        check.tick(s,false,10_000,EnumSet.noneOf(Kind.class));
        assertNull(check.tick(at(30,64,30),false,10_050,EnumSet.of(Kind.ROTATION)));
        check.reset();
        assertNull(check.tick(at(90,64,90),false,10_100,ALL),"after a reset the next tick is a fresh baseline");
    }

    @Test void settingsChooseTheChecks(){
        var config=new ClientConfig();
        assertEquals(ALL,StaffCheck.enabled(config),"all on by default");
        config.staffCheckHotbarMenu=false;config.staffCheckCage=false;
        assertEquals(EnumSet.of(Kind.ROTATION,Kind.BLOCK,Kind.TELEPORT),StaffCheck.enabled(config));
        var old=new com.google.gson.Gson().fromJson("{\"theme\":\"Midnight\"}",ClientConfig.class);
        assertTrue(old.staffCheckRotation&&old.staffCheckBlocks&&old.staffCheckCage&&old.staffCheckHotbarMenu&&old.staffCheckTeleport);
    }
}
