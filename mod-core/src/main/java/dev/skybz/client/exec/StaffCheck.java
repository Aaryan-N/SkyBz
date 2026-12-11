package dev.skybz.client.exec;

import dev.skybz.client.config.ClientConfig;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Spots the usual staff macro checks by comparing what the client sees from one tick to the next, so AutoBuy can stop
 * the moment one happens instead of carrying on as if nothing changed:
 * <ul>
 *   <li>ROTATION: the camera turned without the mouse moving (and not by Anti-AFK's own glances).
 *   <li>BLOCK: a block appeared right next to the player, at feet or head level or just above the head.
 *   <li>CAGE: the player is suddenly boxed in on all four sides at feet and head level, with a ceiling.
 *   <li>HOTBAR: the selected hotbar slot changed without a key press.
 *   <li>MENU: a screen AutoBuy did not open (inventory, SkyBlock menu, sign, ...) appeared without a key press.
 *   <li>TELEPORT: the player moved further in one tick than their own velocity, speed, jump and step-up can explain,
 *       or the world changed. For a few seconds after joining a world only a world change counts: the client shows the
 *       player at a placeholder spot until the server sends where they really are.
 * </ul>
 * The player's own input (keys, mouse, typing a command) explains any of these, so nothing is reported for
 * {@link #INPUT_GRACE_MS} after it. A server transfer Hypixel announced (a reboot's "Evacuating to Hub...") or AutoBuy
 * asked for (/privateisland) is not one either: {@link #expectTransfer} pauses every check until {@link #ARRIVAL_MS}
 * after the new world appears. All methods are called on the client thread; the class holds no game objects.
 */
public final class StaffCheck {
    public enum Kind {
        CAGE("cage"), TELEPORT("teleport"), BLOCK("block placed next to you"), ROTATION("camera rotated"),
        HOTBAR("hotbar slot changed"), MENU("menu opened");
        public final String label;
        Kind(String label){this.label=label;}
    }

    /**
     * Horizontal blocks in one tick beyond what the player's velocity and speed explain. A fixed limit is not enough:
     * at high SkyBlock speed a sprint-jump alone covers more than 1.5 blocks in a tick.
     */
    public static final double TELEPORT_BLOCKS=1.5;
    /**
     * Horizontal blocks per tick one unit of movement speed attribute can add: walking input accelerates by about 1.33
     * times the attribute on ordinary ground, plus 0.2 for a sprint-jump, with room to spare.
     */
    public static final double SPEED_STEP=2.0;
    /**
     * Upward blocks in one tick, beyond the player's upward velocity, never reached without a teleport; raised to the
     * player's own {@code rise} (jump plus step-up: 0.42 + 0.6 = 1.02 in vanilla, more with Jump Boost) plus
     * {@link #RISE_MARGIN} when that is higher.
     */
    public static final double TELEPORT_UP=1.0;
    public static final double RISE_MARGIN=0.25;
    /** Downward blocks in one tick beyond terminal falling speed (about 3.9). */
    public static final double TELEPORT_DOWN=4.0;
    /** Degrees of yaw or pitch the camera may drift in one tick without the mouse. */
    public static final float ROTATION_DEGREES=5f;
    /** How long the player's own input explains whatever happens next (a typed /warp takes a moment to arrive). */
    public static final long INPUT_GRACE_MS=3000;

    /**
     * What the client shows at the start of a tick.
     *
     * @param world    the current level; compared by {@link Objects#equals}, so the game's level object works
     * @param vx       the player's velocity in blocks per tick (vx, vy, vz), which already includes knockback and pads
     * @param speed    the player's movement speed attribute (0.1 walking at 100 Speed, 0.13 sprinting)
     * @param rise     the most the player can rise in one tick on their own: jump strength, Jump Boost and step height
     * @param settling the player joined this world moments ago and the server may still be placing them
     * @param solid    bit {@link #bit(int,int,int)} set for each blocking block around the player's block position
     *                 (x and z -1..1, y 0..2: feet, head, above the head)
     * @param screen   null for no screen (or only the pause menu), otherwise something identifying it (its title)
     * @param own      the screen is one AutoBuy opened (its auction or confirmation)
     */
    public record Snapshot(Object world,double x,double y,double z,double vx,double vy,double vz,double speed,double rise,
                           float yaw,float pitch,int slot,int blockX,int blockY,int blockZ,int solid,String screen,boolean own,
                           boolean settling) {}

    private Snapshot last;
    private long lastInput=Long.MIN_VALUE/2,transferUntil=Long.MIN_VALUE/2;
    /** How long an announced transfer may take to change the world. */
    public static final long TRANSFER_MS=20_000;
    /** After the world changed during a transfer: the server places the player, turns the camera, opens nothing. */
    public static final long ARRIVAL_MS=5_000;
    private String detail="";

    /** Bit for the block at (dx, dy, dz) from the player's block position; dx and dz -1..1, dy 0..2. */
    public static int bit(int dx,int dy,int dz){return 1<<((dy*3+(dz+1))*3+(dx+1));}

    /** Boxed in: all four sides blocked at feet and head level, and a block above the head. */
    public static boolean enclosed(int solid){
        int walls=bit(1,0,0)|bit(-1,0,0)|bit(0,0,1)|bit(0,0,-1)|bit(1,1,0)|bit(-1,1,0)|bit(0,1,1)|bit(0,1,-1)|bit(0,2,0);
        return (solid&walls)==walls;
    }

    /** The checks switched on in the settings (the hotbar/menu toggle covers both). */
    public static Set<Kind> enabled(ClientConfig config){
        var out=EnumSet.noneOf(Kind.class);
        if(config.staffCheckRotation)out.add(Kind.ROTATION);
        if(config.staffCheckBlocks)out.add(Kind.BLOCK);
        if(config.staffCheckCage)out.add(Kind.CAGE);
        if(config.staffCheckHotbarMenu){out.add(Kind.HOTBAR);out.add(Kind.MENU);}
        if(config.staffCheckTeleport)out.add(Kind.TELEPORT);
        return out;
    }

    /** Forgets the previous tick, e.g. while nothing runs, so a later start compares against a fresh baseline. */
    public void reset(){last=null;}

    /**
     * A server transfer is on its way (Hypixel evacuating a rebooting server, or AutoBuy's own /privateisland): no
     * check reports anything for {@link #TRANSFER_MS}, or until {@link #ARRIVAL_MS} after the world changes.
     */
    public void expectTransfer(long time){transferUntil=Math.max(transferUntil,time+TRANSFER_MS);}

    /** Hypixel's warning that the server will reboot (a system message, formatting codes removed). */
    public static boolean restartNotice(String text){return text!=null&&text.startsWith("[Important] This server will restart soon");}
    /** Hypixel moving everyone off a rebooting server ("Evacuating to Hub..."). */
    public static boolean evacuation(String text){return text!=null&&text.startsWith("Evacuating to ");}
    /** Hypixel's "Sending to server mini39S..." before any transfer. */
    public static boolean sendingToServer(String text){return text!=null&&text.startsWith("Sending to server ");}

    /** What the last reported check measured, for the log (e.g. how far the player moved). */
    public String detail(){return detail;}

    /**
     * Compares {@code now} with the previous tick and returns the first enabled check it looks like, or null. The
     * snapshot becomes the new baseline either way.
     *
     * @param input the player pressed a key, clicked or moved the mouse since the previous tick
     */
    public Kind tick(Snapshot now,boolean input,long time,Set<Kind> enabled){
        Objects.requireNonNull(now);
        if(input)lastInput=time;
        var before=last;last=now;
        if(time<transferUntil){
            // Arrived: only the arrival itself is left to wait for.
            if(before!=null&&!Objects.equals(before.world(),now.world()))transferUntil=time+ARRIVAL_MS;
            return null;
        }
        if(before==null||time-lastInput<INPUT_GRACE_MS)return null;
        for(var kind:Kind.values())if(enabled.contains(kind)&&seen(kind,before,now)){detail=describe(kind,before,now);return kind;}
        return null;
    }

    /**
     * Updates the baseline after AutoBuy itself changed something this tick (Anti-AFK turns the camera and walks), so
     * the next tick does not mistake it for a staff check.
     */
    public void expect(float yaw,float pitch){
        if(last!=null)last=new Snapshot(last.world(),last.x(),last.y(),last.z(),last.vx(),last.vy(),last.vz(),last.speed(),last.rise(),yaw,pitch,last.slot(),
                last.blockX(),last.blockY(),last.blockZ(),last.solid(),last.screen(),last.own(),last.settling());
    }

    private static boolean seen(Kind kind,Snapshot a,Snapshot b){
        boolean sameBlock=a.blockX()==b.blockX()&&a.blockY()==b.blockY()&&a.blockZ()==b.blockZ();
        return switch(kind){
            case CAGE -> enclosed(b.solid())&&!(sameBlock&&enclosed(a.solid()));
            case TELEPORT -> {
                if(!Objects.equals(a.world(),b.world()))yield true;
                if(b.settling())yield false;
                yield Math.hypot(b.x()-a.x(),b.z()-a.z())>horizontalLimit(a)||b.y()-a.y()>upLimit(a)
                        ||b.y()-a.y()<-TELEPORT_DOWN;
            }
            // Only blocks that appeared while the player stood still: walking changes which blocks are "around".
            case BLOCK -> sameBlock&&(b.solid()&~a.solid())!=0;
            case ROTATION -> Math.abs(wrap(b.yaw()-a.yaw()))>ROTATION_DEGREES||Math.abs(b.pitch()-a.pitch())>ROTATION_DEGREES;
            case HOTBAR -> a.slot()!=b.slot();
            case MENU -> b.screen()!=null&&!b.own()&&!b.screen().equals(a.screen());
        };
    }

    private static String describe(Kind kind,Snapshot a,Snapshot b){
        // The menu's title, so a false alarm can be told from a real check afterwards.
        if(kind==Kind.MENU)return b.screen()==null?"":b.screen().substring(b.screen().indexOf(':')+1);
        if(kind!=Kind.TELEPORT)return "";
        if(!Objects.equals(a.world(),b.world()))return "world changed";
        return String.format(java.util.Locale.ROOT,"moved %.2f sideways (limit %.2f), %+.2f up (limit %.2f); velocity %.2f/%.2f/%.2f, speed %.3f",
                Math.hypot(b.x()-a.x(),b.z()-a.z()),horizontalLimit(a),b.y()-a.y(),upLimit(a),a.vx(),a.vy(),a.vz(),a.speed());
    }

    /** Furthest the player can move sideways in the tick after {@code a}: its velocity plus what input can add. */
    public static double horizontalLimit(Snapshot a){
        return TELEPORT_BLOCKS+Math.hypot(a.vx(),a.vz())+SPEED_STEP*Math.max(0,a.speed());
    }

    /** Highest the player can rise in the tick after {@code a}: upward velocity plus a jump and a step-up. */
    public static double upLimit(Snapshot a){
        return Math.max(TELEPORT_UP,a.rise()+RISE_MARGIN)+Math.max(0,a.vy());
    }

    /** Degrees wrapped to -180..180. */
    static float wrap(float degrees){
        float d=degrees%360f;
        if(d>=180f)d-=360f;
        if(d<-180f)d+=360f;
        return d;
    }
}
