package dev.skybz.client.exec;

import dev.skybz.client.config.ClientConfig;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.random.RandomGenerator;

/**
 * Flip for a while, log out for a while, log back in and carry on, like a player taking breaks. Each flipping stretch
 * and each break gets a fresh random length (base +/- variance). The class only decides; the client does what each
 * {@link Action} says. All methods are called on the client thread.
 * <ol>
 *   <li>FLIPPING: an armed session runs until its stretch is up.
 *   <li>STOPPING: waits for nothing to be bought, claimed or listed (at most {@link #STOP_WAIT_MS}), then disarms and
 *       logs out.
 *   <li>RESTING: logged out until the break is up. Joining a server yourself ends the cycle.
 *   <li>CONNECTING: connects to the same server again, retrying a failed connection.
 *   <li>JOINING: back in, goes to SkyBlock if needed, then to the private island ({@code /privateisland}) if not
 *       there yet, waits a moment and arms; once armed, FLIPPING starts again.
 * </ol>
 * Disarming (F8), F10, a staff check, a mode change or a reload ends the cycle.
 *
 * <p>{@link #restNow} starts a break straight away and {@link #backNow} ends one early (Talon's /rest and /flip). A
 * break started that way also runs with the rest cycle switched off: AutoBuy then logs back in, re-arms and stops
 * there instead of scheduling the next break. {@link #restUntil} is the same with a break that ends at a set time
 * ({@code /autobuy start 00:00}), and it may start disarmed: it logs out at once and arms when it is back.
 *
 * <p>{@link #afkLobby} is a break forced by Hypixel moving the player to the AFK lobby: it logs out at once for
 * {@link #AFK_BREAK_MS}, then logs back in and carries on as after any break.
 */
public final class RestCycle {
    public enum Phase { OFF, FLIPPING, STOPPING, RESTING, CONNECTING, JOINING }
    public enum Action { NONE, DISCONNECT, CONNECT, JOIN_SKYBLOCK, GO_TO_ISLAND, ARM, GIVE_UP }

    /** Longest wait for the queue, a claim or a listing to finish before logging out anyway (never mid-purchase). */
    public static final long STOP_WAIT_MS=120_000;
    /** How long logging out may take before being in a world again means the player joined a server themselves. */
    public static final long LEAVE_MS=5_000;
    /** A connection that has not put the player in a world by then is tried again. */
    public static final long CONNECT_RETRY_MS=60_000;
    public static final int CONNECT_ATTEMPTS=5;
    /** After joining: when to send /skyblock if not in SkyBlock, and how often to repeat it. */
    public static final long SKYBLOCK_AFTER_MS=5_000,SKYBLOCK_RETRY_MS=20_000;
    public static final int SKYBLOCK_ATTEMPTS=3;
    /** In SkyBlock but not on the private island: when to send /privateisland, how often to repeat it, how many times. */
    public static final long ISLAND_AFTER_MS=3_000,ISLAND_RETRY_MS=15_000;
    public static final int ISLAND_ATTEMPTS=3;
    /** How long to stay logged out after being moved to the AFK lobby. */
    public static final long AFK_BREAK_MS=5*60_000L;
    /** In SkyBlock, a random settle time in this range before arming (the tab list and scoreboard arrive first). */
    public static final long SETTLE_MIN_MS=8_000,SETTLE_MAX_MS=20_000;
    /** Arming that fails (cookie, purse not shown yet...) is retried this often. */
    public static final long ARM_RETRY_MS=5_000;
    /** Back in a world but still not armed after this long: the cycle gives up and leaves the player logged in. */
    public static final long JOIN_GIVE_UP_MS=180_000;

    private final RandomGenerator random;
    private Phase phase=Phase.OFF;
    private long phaseStart,deadline,lastAction;
    private int attempts,islandAttempts;
    /** When JOINING first saw SkyBlock (0: not in SkyBlock), and when /privateisland was last sent. */
    private long skyblockSince,lastIsland;
    private String reason="";
    /** A break asked for with {@link #restNow}, which runs even with the rest cycle off. */
    private boolean manual;
    /** Length of the next break from {@link #restNow}, or 0 for the configured one. */
    private long breakMs;
    /** When the next break from {@link #restUntil} ends, or 0. */
    private long breakUntil;
    /** A break from {@link #restUntil} started while disarmed: logging out needs no armed session. */
    private boolean disarmedStart;

    public RestCycle() {this(RandomGenerator.getDefault());}
    public RestCycle(RandomGenerator random) {this.random=Objects.requireNonNull(random);}

    public Phase phase() {return phase;}
    /** When the current stretch or break ends (FLIPPING, RESTING), otherwise 0. */
    public long deadline() {return phase==Phase.FLIPPING||phase==Phase.RESTING?deadline:0;}
    /** Why the cycle last ended or gave up, for the player. */
    public String reason() {return reason;}
    /** Logged out by the cycle, or on the way back in: the client is not the player's to judge. */
    public boolean away() {return phase==Phase.RESTING||phase==Phase.CONNECTING||phase==Phase.JOINING;}

    public void cancel(String why) {manual=false;breakMs=0;breakUntil=0;disarmedStart=false;if(phase!=Phase.OFF){phase=Phase.OFF;reason=why;}}

    /**
     * Take a break now: finish what is being bought, claimed or listed, then log out for {@code minutes} (0: the
     * configured break length). During a break it sets a new break length from now instead.
     *
     * @param session an armed session is running
     * @return null when the break is on its way, or why it cannot start
     */
    public String restNow(long now,long minutes,boolean session) {
        if(minutes<0)return "INVALID BREAK LENGTH";
        switch(phase) {
            case RESTING -> {if(minutes==0)return "ALREADY ON A BREAK";deadline=now+minutes*60_000L;return null;}
            case CONNECTING,JOINING -> {return "LOGGING BACK IN";}
            case STOPPING -> {breakMs=minutes*60_000L;breakUntil=0;manual=true;return null;}
            default -> {
                if(!session)return "NOT FLIPPING: arm AutoBuy first";
                manual=true;breakMs=minutes*60_000L;reason="";
                enter(Phase.STOPPING,now);
                return null;
            }
        }
    }

    /**
     * Stay logged out until {@code until}, then log back in, arm and flip: a delayed start. Armed, it first finishes
     * what is being bought, claimed or listed, as {@link #restNow} does; disarmed, it logs out straight away. During a
     * break it moves the end of the break to {@code until} instead.
     *
     * @param session an armed session is running
     * @return null when the break is on its way, or why it cannot start
     */
    public String restUntil(long now,long until,boolean session) {
        if(until<=now)return "THAT TIME HAS PASSED";
        switch(phase) {
            case RESTING -> {deadline=until;return null;}
            case CONNECTING,JOINING -> {return "LOGGING BACK IN";}
            case STOPPING -> {breakUntil=until;breakMs=0;manual=true;return null;}
            default -> {
                manual=true;breakMs=0;breakUntil=until;reason="";disarmedStart=!session;
                enter(Phase.STOPPING,now);
                return null;
            }
        }
    }

    /**
     * Hypixel moved the player to the AFK lobby: log out now for {@link #AFK_BREAK_MS} (nothing can be bought or listed
     * from there anyway), then log back in, go to SkyBlock and the island, and arm. Runs with the rest cycle off too.
     *
     * @param session an armed session is running (it stays one after an automatic disarm)
     * @return null when the caller should log out now (as for {@link Action#DISCONNECT}), or why not
     */
    public String afkLobby(long now,boolean session) {
        if(phase==Phase.RESTING||phase==Phase.CONNECTING)return "ALREADY AWAY";
        if(!session&&phase!=Phase.JOINING&&phase!=Phase.STOPPING)return "NOT FLIPPING";
        manual=true;breakMs=0;breakUntil=0;disarmedStart=false;reason="";
        enter(Phase.RESTING,now);
        deadline=now+AFK_BREAK_MS;
        return null;
    }

    /** Hypixel's message for being moved to the AFK lobby, or for being in it (formatting codes already removed). */
    public static boolean isAfkLobbyMessage(String text) {
        String t=text==null?"":text.trim();
        return t.startsWith("You are being transferred to the")&&t.endsWith("for being AFK!")
                ||t.startsWith("You are AFK. Move around to return from AFK.");
    }

    /**
     * End a break now and log back in, or call off one that is about to start.
     *
     * @return null when done, or why there is nothing to end
     */
    public String backNow(long now,ClientConfig config) {
        switch(phase) {
            case RESTING -> {deadline=now;return null;}
            case STOPPING -> {
                boolean disarmed=disarmedStart;
                manual=false;breakMs=0;breakUntil=0;disarmedStart=false;
                if(config.restCycle&&!disarmed)flip(now,config);else cancel("BREAK CALLED OFF");
                return null;
            }
            case CONNECTING,JOINING -> {return "ALREADY LOGGING BACK IN";}
            default -> {return "NOT ON A BREAK";}
        }
    }

    /**
     * One client tick.
     *
     * @param session   an armed session is running (it stays one after an automatic disarm, until the player stops it)
     * @param idle      nothing is being bought, queued, claimed or listed
     * @param buying    an auction is open or a purchase is waiting for its result: never logged out of
     * @param inWorld   connected and in a world
     * @param inSkyBlock the SkyBlock scoreboard is shown
     * @param armed     AutoBuy is armed
     */
    public Action tick(long now,ClientConfig config,boolean session,boolean idle,boolean buying,boolean inWorld,boolean inSkyBlock,boolean armed) {
        return tick(now,config,session,idle,buying,inWorld,inSkyBlock,true,armed);
    }

    /** @param onIsland on the player's own private island (the scoreboard shows "Your Island") */
    public Action tick(long now,ClientConfig config,boolean session,boolean idle,boolean buying,boolean inWorld,boolean inSkyBlock,boolean onIsland,boolean armed) {
        if((!config.restCycle||config.restCycleHeld)&&!manual){cancel("REST CYCLE OFF");return Action.NONE;}
        switch(phase) {
            case OFF -> {if(session)flip(now,config);}
            case FLIPPING -> {
                if(!session)cancel("SESSION STOPPED");
                else if(now>=deadline)enter(Phase.STOPPING,now);
            }
            case STOPPING -> {
                if(!session&&!disarmedStart){cancel("SESSION STOPPED");break;}
                if(idle||!buying&&now-phaseStart>=STOP_WAIT_MS){
                    enter(Phase.RESTING,now);
                    deadline=breakUntil>0?Math.max(now,breakUntil):now+(breakMs>0?breakMs:pick(config.restBreakMinutes,config.restBreakVarianceMinutes));
                    breakMs=0;breakUntil=0;disarmedStart=false;
                    return Action.DISCONNECT;
                }
            }
            case RESTING -> {
                // Joined a server while resting: the player is back themselves.
                if(inWorld&&now-phaseStart>=LEAVE_MS){cancel("JOINED BY THE PLAYER");break;}
                if(now>=deadline){enter(Phase.CONNECTING,now);attempts=1;lastAction=now;return Action.CONNECT;}
            }
            case CONNECTING -> {
                if(inWorld){enter(Phase.JOINING,now);attempts=0;islandAttempts=0;skyblockSince=0;lastIsland=lastAction=Long.MIN_VALUE/2;deadline=now+settle();break;}
                if(now-lastAction>=CONNECT_RETRY_MS){
                    if(attempts>=CONNECT_ATTEMPTS){cancel("COULD NOT RECONNECT");return Action.GIVE_UP;}
                    attempts++;lastAction=now;return Action.CONNECT;
                }
            }
            case JOINING -> {
                if(armed&&!config.restCycle){manual=false;phase=Phase.OFF;reason="BACK FROM THE BREAK";break;}
                if(armed){manual=false;flip(now,config);break;}
                if(!inWorld){enter(Phase.CONNECTING,now);attempts=1;lastAction=now;break;}
                if(now-phaseStart>=JOIN_GIVE_UP_MS){cancel("COULD NOT ARM AFTER RECONNECTING");return Action.GIVE_UP;}
                if(!inSkyBlock){
                    // Settling starts over once SkyBlock is reached.
                    deadline=now+settle();skyblockSince=0;
                    if(now-phaseStart>=SKYBLOCK_AFTER_MS&&attempts<SKYBLOCK_ATTEMPTS&&now-lastAction>=SKYBLOCK_RETRY_MS){attempts++;lastAction=now;return Action.JOIN_SKYBLOCK;}
                    break;
                }
                if(skyblockSince==0)skyblockSince=now;
                // Flip from the private island: the hub or a lobby is where players and staff are. A moment after
                // reaching SkyBlock (the scoreboard shows where the player is), then again if the warp did not happen.
                if(!onIsland&&islandAttempts<ISLAND_ATTEMPTS){
                    deadline=now+settle();
                    if(now-skyblockSince>=ISLAND_AFTER_MS&&now-lastIsland>=ISLAND_RETRY_MS){islandAttempts++;lastIsland=now;return Action.GO_TO_ISLAND;}
                    break;
                }
                if(now>=deadline&&now-lastAction>=ARM_RETRY_MS){lastAction=now;return Action.ARM;}
            }
        }
        return Action.NONE;
    }

    private static final Pattern CLOCK=Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?");
    private static final Pattern IN=Pattern.compile("(?:(\\d+)h)?\\s*(?:(\\d+)m)?");

    /**
     * When a delayed start given as {@code 00:00}, {@code 23:30}, {@code 12am}, {@code 6:30pm}, {@code midnight} or
     * {@code noon} (the next time the clock shows it), or as a wait such as {@code 2h}, {@code 90m} or {@code 1h30m}.
     *
     * @return the start time, or null if the text is not one of those
     */
    public static ZonedDateTime startAt(String text,ZonedDateTime now) {
        String t=text.trim().toLowerCase(Locale.ROOT);
        if(t.equals("midnight"))t="0:00";
        if(t.equals("noon"))t="12:00";
        var wait=IN.matcher(t);
        if(!t.isEmpty()&&wait.matches()&&(wait.group(1)!=null||wait.group(2)!=null)) {
            long minutes=(wait.group(1)==null?0:Long.parseLong(wait.group(1))*60)+(wait.group(2)==null?0:Long.parseLong(wait.group(2)));
            return minutes<1||minutes>7*24*60?null:now.plusMinutes(minutes);
        }
        var m=CLOCK.matcher(t);
        if(!m.matches()||m.group(2)==null&&m.group(3)==null)return null;
        int h=Integer.parseInt(m.group(1)),min=m.group(2)==null?0:Integer.parseInt(m.group(2));
        if(min>59)return null;
        if(m.group(3)!=null) {
            if(h<1||h>12)return null;
            h=h%12+(m.group(3).equals("pm")?12:0);
        } else if(h>23)return null;
        var at=now.truncatedTo(ChronoUnit.MINUTES).with(LocalTime.of(h,min));
        return at.isAfter(now)?at:at.plusDays(1).with(LocalTime.of(h,min));
    }

    /** Milliseconds from {@code now} until {@link #startAt}, or -1 if the text is not a time. */
    public static long msUntilStart(String text,ZonedDateTime now) {
        var at=startAt(text,now);
        return at==null?-1:Duration.between(now,at).toMillis();
    }

    private void flip(long now,ClientConfig config) {
        enter(Phase.FLIPPING,now);
        deadline=now+pick(config.restFlipMinutes,config.restFlipVarianceMinutes);
        reason="";
    }

    private void enter(Phase next,long now) {phase=next;phaseStart=now;}

    private long settle() {return random.nextLong(SETTLE_MIN_MS,SETTLE_MAX_MS+1);}

    /** Minutes +/- variance, in ms, never under a minute. */
    long pick(long minutes,long variance) {
        long m=variance==0?minutes:random.nextLong(minutes-variance,minutes+variance+1);
        return Math.max(1,m)*60_000L+random.nextLong(0,60_000);
    }
}
