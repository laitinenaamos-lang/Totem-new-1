package com.example.totem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Display;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Firework;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

/**
 * The whole pop sequence after the totem pops.
 *
 * ORBIT : nine glowing totems circle the holder for 6 seconds.
 * FLY   : they fly straight out (0.75 blocks/tick, through walls). Four rings (6, 24, 42 and 60 blocks, equally
 *         spaced) go off when they reach them: purple particles + explosion sound, and everyone inside the ring
 *         who is within 5 blocks (up) or (down) of the holder's height is lifted (20, 25, 30, 35 blocks).
 *         The totems split in two at the first three rings. Anything they pass is hit for 1 heart of true damage,
 *         knocked back 3 blocks and slowed.
 * FINAL : the totems circle at the last ring. Lifted things slow down over the last 5 blocks and hover. When all of
 *         them have stopped, everything inside the field loses its momentum, projectiles and items freeze, and
 *         everything floats for 2 seconds.
 * FALL  : the totem ring falls and vanishes on touching the ground. One second later everything that is at least
 *         10 blocks above the pop height slams down and takes 4 hearts of true damage. Ender pearls inside the field
 *         hover in a ring around the holder meanwhile and are released at the very end.
 */
public final class PopSequence implements Listener {
    public static final int COUNT = 9;
    public static final double HEIGHT = 1.3;

    // totems
    public static final int ORBIT_TICKS = 120;               // 6 seconds
    public static final double ORBIT_RADIUS = 6.0;
    public static final double ORBIT_DEGREES_PER_TICK = 10.0;
    public static final int EXPAND_TICKS = 10;
    public static final double OUT_SPEED = 0.75;             // blocks per tick (half of the old speed)
    public static final double[] RING_RADII = {6.0, 24.0, 42.0, 60.0};
    public static final double FINAL_SPIN_DEGREES_PER_TICK = 1.0;
    public static final double SPLIT_SCALE = 1.0 / 1.5;
    public static final double HIT_RADIUS = 1.2;
    public static final double OUT_DAMAGE = 2.0;             // 1 heart, true
    public static final double OUT_KNOCKBACK = 3.0;
    public static final int SLOW_TICKS = 60;
    public static final int SLOW_AMPLIFIER = 1;              // Slowness II

    // field
    public static final double LIFT_BASE = 15.0;             // ring k lifts 15 + 5k blocks: 20, 25, 30, 35
    public static final double LIFT_STEP = 5.0;
    public static final double CAPTURE_Y_RANGE = 5.0;        // only things within 5 blocks up/down of the holder
    public static final double RISE_SPEED = 1.0;
    public static final double FADE_BLOCKS = 5.0;            // slow down over the last 5 blocks
    public static final double ARRIVE_EPS = 0.2;
    public static final int STOP_TIMEOUT_TICKS = 100;
    public static final int FLOAT_TICKS = 40;                // 2 seconds
    public static final int SLAM_DELAY_TICKS = 20;           // 1 second after the totems start to fall
    public static final double SLAM_SPEED = 2.5;
    public static final int SLAM_TIMEOUT_TICKS = 100;
    public static final double SLAM_MIN_HEIGHT = 10.0;
    public static final double SLAM_DAMAGE = 8.0;            // 4 hearts, true
    public static final double TOTEM_FALL_STRAGGLER = 8.0;
    public static final double TOTEM_FALL_CAP = 64.0;
    public static final double PEARL_ORBIT_RADIUS = 3.0;
    public static final double PEARL_SPIN_DEGREES_PER_TICK = 6.0;

    // visuals
    public static final double SOUND_RANGE = 30.0;
    public static final int BURST_TICKS = 10;
    public static final Color PURPLE = Color.fromRGB(165, 70, 255);
    public static final Color DARK_PURPLE = Color.fromRGB(110, 40, 190);
    /** Sparse floating purple particles over the affected area, up to this far above the highest lift (35 blocks). */
    public static final double AMBIENT_EXTRA_HEIGHT = 10.0;
    public static final double AMBIENT_RANGE = 16.0;         // around each viewer
    public static final int AMBIENT_PER_PLAYER_PER_TICK = 6; // raise for denser, lower for sparser

    public static final List<Color> COLORS = List.of(
            Color.fromRGB(255, 50, 50), Color.fromRGB(255, 150, 30), Color.fromRGB(255, 235, 60),
            Color.fromRGB(150, 255, 50), Color.fromRGB(40, 220, 100), Color.fromRGB(50, 230, 235),
            Color.fromRGB(60, 110, 255), Color.fromRGB(165, 70, 255), Color.fromRGB(255, 90, 200));

    private enum Stage { ORBIT, FLY, FINAL, FALL }

    private enum HeldPhase { RISE, HOVER, SLAM, PEARL }

    private final JavaPlugin plugin;
    private final NamespacedKey vindicatorKey;
    private final NamespacedKey creeperKey;
    private final ArrayList<Volley> active = new ArrayList<>();

    public PopSequence(JavaPlugin plugin) {
        this.plugin = plugin;
        this.vindicatorKey = new NamespacedKey(plugin, "vindicator_owner");
        this.creeperKey = new NamespacedKey(plugin, "popblast_creeper");
    }

    public void start(Player holder) {
        Volley volley = new Volley(holder);
        active.add(volley);
        volley.task = plugin.getServer().getScheduler().runTaskTimer(plugin, volley, 1L, 1L);
    }

    public void shutdown() {
        for (Volley volley : new ArrayList<>(active)) {
            volley.finish();
        }
    }

    /** Ender pearls cannot teleport anyone inside a field that has stopped, until the sequence is over. */
    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getCause() != PlayerTeleportEvent.TeleportCause.ENDER_PEARL) {
            return;
        }
        for (Volley volley : active) {
            if (volley.frozen && volley.inField(event.getFrom())) {
                event.setCancelled(true);
                return;
            }
        }
    }

    private static ItemDisplay spawnDisplay(Location at, Color color) {
        ItemDisplay display = at.getWorld().spawn(at, ItemDisplay.class);
        display.setItemStack(new ItemStack(Material.TOTEM_OF_UNDYING));
        display.setGlowing(true);
        display.setGlowColorOverride(color);
        display.setBillboard(Display.Billboard.CENTER);
        display.setTeleportDuration(2);
        display.setPersistent(false);
        return display;
    }

    private static void applyScale(ItemDisplay display, double scale) {
        float s = (float) scale;
        display.setInterpolationDelay(0);
        display.setInterpolationDuration(10);
        display.setTransformation(new Transformation(
                new Vector3f(), new AxisAngle4f(), new Vector3f(s, s, s), new AxisAngle4f()));
    }

    private final class Totem {
        final Color color;
        final ItemDisplay display;
        final Location pos;
        double angle;
        double scale = 1.0;
        double fallSpeed;
        boolean done;

        Totem(Color color, ItemDisplay display, Location pos) {
            this.color = color;
            this.display = display;
            this.pos = pos;
        }

        void sync() {
            if (display.isValid()) {
                display.teleport(pos);
            }
        }

        void remove() {
            done = true;
            if (display.isValid()) {
                display.remove();
            }
        }
    }

    private final class Held {
        final Entity entity;
        final boolean living;
        final boolean pearl;
        HeldPhase phase = HeldPhase.RISE;
        double apexY;
        double lastX;
        double lastZ;
        int slamTicks;

        Held(Entity entity) {
            this.entity = entity;
            this.living = entity instanceof LivingEntity;
            this.pearl = entity instanceof EnderPearl;
            this.lastX = entity.getLocation().getX();
            this.lastZ = entity.getLocation().getZ();
        }
    }

    private final class Volley implements Runnable {
        private final Player holder;
        private final World world;
        private final double popY;
        private final List<Totem> totems = new ArrayList<>();
        private final Set<UUID> hitGoing = new HashSet<>();
        private final Map<UUID, Held> held = new LinkedHashMap<>();
        private BukkitTask task;
        private Location origin;
        private Stage stage = Stage.ORBIT;
        private int tick;
        private int orbitTicks;
        private int nextRing;
        private int finalStart;
        private int floatEnd;
        private int slamStart;
        private double radius = ORBIT_RADIUS;
        private double minLandedY = Double.MAX_VALUE;
        private double pearlSpin;
        private boolean frozen;
        private boolean slamBegun;
        private boolean markerOn;
        private boolean finished;

        Volley(Player holder) {
            this.holder = holder;
            this.world = holder.getWorld();
            this.popY = holder.getLocation().getY();
            Location start = holder.getLocation().add(0.0, HEIGHT, 0.0);
            for (int i = 0; i < COUNT; i++) {
                Color color = COLORS.get(i % COLORS.size());
                totems.add(new Totem(color, spawnDisplay(start, color), start.clone()));
            }
        }

        boolean inField(Location at) {
            if (origin == null || at.getWorld() != world) {
                return false;
            }
            double dx = at.getX() - origin.getX();
            double dz = at.getZ() - origin.getZ();
            double max = RING_RADII[RING_RADII.length - 1] + 0.5;
            return dx * dx + dz * dz <= max * max;
        }

        @Override
        public void run() {
            if (finished) {
                return;
            }
            tick++;
            if (!holder.isOnline() || holder.isDead() || holder.getWorld() != world) {
                finish();
                return;
            }
            switch (stage) {
                case ORBIT -> orbitStep();
                case FLY -> flyStep();
                case FINAL -> finalStep();
                case FALL -> fallStep();
            }
            if (finished || origin == null) {
                return;
            }
            heldStep();
            markerStep();
            ambientStep();
            if (stage == Stage.FALL && slamBegun && totems.stream().allMatch(t -> t.done)
                    && held.values().stream().noneMatch(h -> h.phase == HeldPhase.SLAM || h.phase == HeldPhase.RISE)) {
                finish();
            }
        }

        // ------------------------------------------------------------------ totems

        private void orbitStep() {
            orbitTicks++;
            Location centre = holder.getLocation();
            double r = ORBIT_RADIUS * Math.min(1.0, (double) orbitTicks / EXPAND_TICKS);
            for (int i = 0; i < totems.size(); i++) {
                Totem t = totems.get(i);
                double angle = Math.toRadians(orbitTicks * ORBIT_DEGREES_PER_TICK + i * (360.0 / COUNT));
                t.pos.setX(centre.getX() + Math.sin(angle) * r);
                t.pos.setY(centre.getY() + HEIGHT);
                t.pos.setZ(centre.getZ() - Math.cos(angle) * r);
                t.sync();
            }
            if (orbitTicks >= ORBIT_TICKS) {
                origin = holder.getLocation().add(0.0, HEIGHT, 0.0);
                for (Totem t : totems) {
                    t.angle = Math.atan2(t.pos.getZ() - origin.getZ(), t.pos.getX() - origin.getX());
                }
                radius = ORBIT_RADIUS;
                stage = Stage.FLY;
                nextRing = 1;
                ringEvent(1); // the first ring goes off as the totems leave the orbit
            }
        }

        private void place(Totem t) {
            t.pos.setX(origin.getX() + Math.cos(t.angle) * radius);
            t.pos.setY(origin.getY());
            t.pos.setZ(origin.getZ() + Math.sin(t.angle) * radius);
        }

        private void flyStep() {
            double target = RING_RADII[nextRing];
            double newRadius = Math.min(target, radius + OUT_SPEED);
            List<LivingEntity> targets = hitCandidates();
            for (Totem t : totems) {
                Location from = t.pos.clone();
                radius = newRadius;
                place(t);
                radius = newRadius;
                sweep(from, t.pos, t.angle, targets);
                t.sync();
            }
            radius = newRadius;
            if (radius >= target - 1.0E-6) {
                int ring = nextRing + 1;
                nextRing++;
                ringEvent(ring);
                if (ring >= RING_RADII.length) {
                    stage = Stage.FINAL;
                    finalStart = tick;
                    markerOn = true;
                }
            }
        }

        private List<LivingEntity> hitCandidates() {
            double r = RING_RADII[RING_RADII.length - 1] + 4.0;
            BoundingBox box = new BoundingBox(origin.getX() - r, popY - 6.0, origin.getZ() - r,
                    origin.getX() + r, popY + 8.0, origin.getZ() + r);
            List<LivingEntity> out = new ArrayList<>();
            for (Entity e : world.getNearbyEntities(box)) {
                if (e instanceof LivingEntity le && eligibleLiving(le) && !held.containsKey(le.getUniqueId())
                        && !hitGoing.contains(le.getUniqueId())) {
                    out.add(le);
                }
            }
            return out;
        }

        private void sweep(Location from, Location to, double angle, List<LivingEntity> targets) {
            if (targets.isEmpty()) {
                return;
            }
            BoundingBox seg = BoundingBox.of(from, to).expand(HIT_RADIUS);
            Vector dir = new Vector(Math.cos(angle), 0.0, Math.sin(angle));
            for (LivingEntity target : targets) {
                if (hitGoing.contains(target.getUniqueId()) || !seg.overlaps(target.getBoundingBox())) {
                    continue;
                }
                hitGoing.add(target.getUniqueId());
                if (!TrueDamage.deal(target, OUT_DAMAGE, holder) || target.isDead()) {
                    continue;
                }
                target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, SLOW_TICKS, SLOW_AMPLIFIER, false, true, true));
                shove(target, dir, OUT_KNOCKBACK);
            }
        }

        private void split() {
            double half = Math.toRadians(360.0 / totems.size() / 4.0); // gaps stay equal as the count doubles
            List<Totem> born = new ArrayList<>();
            for (Totem t : new ArrayList<>(totems)) {
                double base = t.angle;
                t.scale *= SPLIT_SCALE;
                t.angle = base - half;
                Totem twin = new Totem(t.color, spawnDisplay(t.pos, t.color), t.pos.clone());
                twin.scale = t.scale;
                twin.angle = base + half;
                applyScale(t.display, t.scale);
                applyScale(twin.display, twin.scale);
                place(t);
                place(twin);
                t.sync();
                twin.sync();
                born.add(twin);
            }
            totems.addAll(born);
        }

        // ------------------------------------------------------------------ rings

        private void ringEvent(int ring) {
            double r = RING_RADII[ring - 1];
            capture(ring, r);
            burst(ring, r);
            ringSound(r);
            if (ring < RING_RADII.length) {
                split();
            }
        }

        private double liftHeight(int ring) {
            return LIFT_BASE + LIFT_STEP * ring;
        }

        private void capture(int ring, double r) {
            double lift = liftHeight(ring);
            BoundingBox box = new BoundingBox(origin.getX() - r, popY - CAPTURE_Y_RANGE - 2.0, origin.getZ() - r,
                    origin.getX() + r, popY + CAPTURE_Y_RANGE + 3.0, origin.getZ() + r);
            for (Entity e : world.getNearbyEntities(box)) {
                if (held.containsKey(e.getUniqueId()) || !capturable(e)) {
                    continue;
                }
                Location l = e.getLocation();
                double dx = l.getX() - origin.getX();
                double dz = l.getZ() - origin.getZ();
                if (dx * dx + dz * dz > r * r || Math.abs(l.getY() - popY) > CAPTURE_Y_RANGE) {
                    continue;
                }
                Held h = addHeld(e);
                h.apexY = l.getY() + lift;
            }
        }

        private Held addHeld(Entity e) {
            Held h = new Held(e);
            if (!(e instanceof Player)) {
                e.setGravity(false);
            }
            if (h.living) {
                slowFall((LivingEntity) e, 60);
            }
            held.put(e.getUniqueId(), h);
            return h;
        }

        private void slowFall(LivingEntity e, int ticks) {
            e.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, ticks, 0, false, false, true));
        }

        private boolean capturable(Entity e) {
            if (e instanceof LivingEntity le) {
                return eligibleLiving(le);
            }
            return eligibleObject(e);
        }

        private boolean eligibleLiving(LivingEntity e) {
            if (e.isDead() || e instanceof ArmorStand || e.getUniqueId().equals(holder.getUniqueId())) {
                return false;
            }
            if (e instanceof Player p) {
                GameMode mode = p.getGameMode();
                if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) {
                    return false;
                }
            }
            var pdc = e.getPersistentDataContainer();
            String owner = pdc.get(vindicatorKey, PersistentDataType.STRING);
            if (owner != null && owner.equals(holder.getUniqueId().toString())) {
                return false;
            }
            return !pdc.has(creeperKey, PersistentDataType.STRING);
        }

        private boolean eligibleObject(Entity e) {
            if (e instanceof Item) {
                return true;
            }
            if (e instanceof Projectile p) {
                if (p instanceof FishHook || p instanceof Firework) {
                    return false;
                }
                ProjectileSource shooter = p.getShooter();
                return !(shooter instanceof Player s && s.getUniqueId().equals(holder.getUniqueId()));
            }
            return false;
        }

        private void ringSound(double r) {
            for (Player p : world.getPlayers()) {
                Location pl = p.getLocation();
                double dx = pl.getX() - origin.getX();
                double dz = pl.getZ() - origin.getZ();
                double d = Math.sqrt(dx * dx + dz * dz);
                double ux = d < 1.0E-6 ? 1.0 : dx / d;
                double uz = d < 1.0E-6 ? 0.0 : dz / d;
                Location point = new Location(world, origin.getX() + ux * r, popY + 1.0, origin.getZ() + uz * r);
                if (pl.distance(point) <= SOUND_RANGE) {
                    p.playSound(point, Sound.ENTITY_GENERIC_EXPLODE, 2.0f, 0.9f);
                }
            }
        }

        /** Purple particles shoot up from the floor (thickest there, thinning out as they rise) with a mirrored set coming down. */
        private void burst(int ring, double r) {
            final int points = Math.min(120, Math.max(24, (int) (Math.PI * 2 * r / 1.6)));
            final double floorY = popY + 0.1;
            final double topY = popY + liftHeight(ring);
            final boolean last = ring == RING_RADII.length;
            new BukkitRunnable() {
                private int t;

                @Override
                public void run() {
                    if (finished || t > BURST_TICKS) {
                        cancel();
                        return;
                    }
                    double progress = (double) t / BURST_TICKS;
                    int count = (int) Math.round(3.0 * (1.0 - progress));
                    if (count > 0) {
                        Particle.DustOptions dust = new Particle.DustOptions(PURPLE, (float) (1.8 - 0.9 * progress));
                        double rise = t * 0.8;
                        for (int i = 0; i < points; i++) {
                            double a = Math.PI * 2 * i / points;
                            double x = origin.getX() + Math.cos(a) * r;
                            double z = origin.getZ() + Math.sin(a) * r;
                            world.spawnParticle(Particle.DUST, x, floorY + rise, z, count, 0.25, 0.15, 0.25, 0.0, dust, true);
                            if (!last) {
                                world.spawnParticle(Particle.DUST, x, topY - rise, z, count, 0.25, 0.15, 0.25, 0.0, dust, true);
                            }
                        }
                    }
                    t++;
                }
            }.runTaskTimer(plugin, 0L, 1L);
        }

        /** The last ring's top particles do not come back down: they stay up as a marker of the area until the end. */
        private void markerStep() {
            if (!markerOn || tick % 4 != 0) {
                return;
            }
            double r = RING_RADII[RING_RADII.length - 1];
            double y = popY + liftHeight(RING_RADII.length);
            Particle.DustOptions dust = new Particle.DustOptions(PURPLE, 1.6f);
            for (int i = 0; i < 120; i++) {
                double a = Math.PI * 2 * i / 120;
                world.spawnParticle(Particle.DUST, origin.getX() + Math.cos(a) * r, y, origin.getZ() + Math.sin(a) * r,
                        1, 0.2, 0.2, 0.2, 0.0, dust, true);
            }
        }

        /**
         * A few purple particles hanging in the air inside the affected area, from the floor up to 10 blocks
         * above the highest anyone can be lifted. Placed around each player so the load stays small.
         */
        private void ambientStep() {
            double top = popY + liftHeight(RING_RADII.length) + AMBIENT_EXTRA_HEIGHT;
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            for (Player viewer : world.getPlayers()) {
                Location vl = viewer.getLocation();
                double lowY = Math.max(popY, vl.getY() - AMBIENT_RANGE);
                double highY = Math.min(top, vl.getY() + AMBIENT_RANGE);
                if (lowY >= highY) {
                    continue;
                }
                for (int i = 0; i < AMBIENT_PER_PLAYER_PER_TICK; i++) {
                    double x = vl.getX() + rnd.nextDouble(-AMBIENT_RANGE, AMBIENT_RANGE);
                    double z = vl.getZ() + rnd.nextDouble(-AMBIENT_RANGE, AMBIENT_RANGE);
                    double dx = x - origin.getX();
                    double dz = z - origin.getZ();
                    if (dx * dx + dz * dz > radius * radius) {
                        continue; // outside the (still expanding) area
                    }
                    double y = rnd.nextDouble(lowY, highY);
                    Color color = rnd.nextBoolean() ? PURPLE : DARK_PURPLE;
                    viewer.spawnParticle(Particle.DUST, x, y, z, 1, 0.0, 0.0, 0.0, 0.0,
                            new Particle.DustOptions(color, 1.0f));
                }
            }
        }

        // ------------------------------------------------------------------ final orbit, float, fall

        private void finalStep() {
            double spin = Math.toRadians(FINAL_SPIN_DEGREES_PER_TICK);
            for (Totem t : totems) {
                t.angle += spin;
                place(t);
                t.sync();
            }
            if (!frozen) {
                boolean settled = tick - finalStart >= 5
                        && held.values().stream().noneMatch(h -> h.phase == HeldPhase.RISE);
                if (settled || tick - finalStart >= STOP_TIMEOUT_TICKS) {
                    frozen = true;
                    floatEnd = tick + FLOAT_TICKS;
                    for (Held h : held.values()) {
                        if (h.phase == HeldPhase.RISE) {
                            h.phase = HeldPhase.HOVER; // anything still climbing (e.g. blocked by a ceiling) stops here
                        }
                        h.entity.setVelocity(new Vector(0, 0, 0)); // momentum reset
                    }
                }
            } else {
                freezeNewObjects();
                if (tick >= floatEnd) {
                    stage = Stage.FALL;
                    slamStart = tick + SLAM_DELAY_TICKS;
                }
            }
        }

        private void freezeNewObjects() {
            double r = RING_RADII[RING_RADII.length - 1];
            BoundingBox box = new BoundingBox(origin.getX() - r, popY - CAPTURE_Y_RANGE, origin.getZ() - r,
                    origin.getX() + r, popY + liftHeight(RING_RADII.length) + 25.0, origin.getZ() + r);
            for (Entity e : world.getNearbyEntities(box)) {
                if (held.containsKey(e.getUniqueId()) || !eligibleObject(e)) {
                    continue;
                }
                Location l = e.getLocation();
                double dx = l.getX() - origin.getX();
                double dz = l.getZ() - origin.getZ();
                if (dx * dx + dz * dz > r * r) {
                    continue;
                }
                Held h = addHeld(e);
                h.phase = (h.pearl && slamBegun) ? HeldPhase.PEARL : HeldPhase.HOVER;
                e.setVelocity(new Vector(0, 0, 0));
            }
        }

        private void fallStep() {
            freezeNewObjects();
            double spin = Math.toRadians(FINAL_SPIN_DEGREES_PER_TICK);
            for (Totem t : totems) {
                if (t.done) {
                    continue;
                }
                t.angle += spin;
                t.fallSpeed = Math.min(1.5, t.fallSpeed + 0.06);
                double newY = t.pos.getY() - t.fallSpeed;
                t.pos.setX(origin.getX() + Math.cos(t.angle) * radius);
                t.pos.setZ(origin.getZ() + Math.sin(t.angle) * radius);
                boolean landed = false;
                int bx = t.pos.getBlockX();
                int bz = t.pos.getBlockZ();
                if (world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    Block below = world.getBlockAt(bx, (int) Math.floor(newY - 0.3), bz);
                    landed = !below.isPassable();
                }
                t.pos.setY(newY);
                if (landed) {
                    minLandedY = Math.min(minLandedY, newY);
                    t.remove();
                } else if ((minLandedY != Double.MAX_VALUE && newY < minLandedY - TOTEM_FALL_STRAGGLER)
                        || newY < origin.getY() - TOTEM_FALL_CAP) {
                    t.remove(); // stragglers over holes vanish 8 blocks below the others
                } else {
                    t.sync();
                }
            }
            if (!slamBegun && tick >= slamStart) {
                slamBegun = true;
                for (Held h : new ArrayList<>(held.values())) {
                    if (h.pearl) {
                        h.phase = HeldPhase.PEARL;
                    } else if (h.entity.getLocation().getY() >= popY + SLAM_MIN_HEIGHT) {
                        h.phase = HeldPhase.SLAM;
                        h.slamTicks = 0;
                    } else {
                        release(h, true); // not high enough: no pull, no damage
                    }
                }
            }
        }

        // ------------------------------------------------------------------ everything caught in the field

        private void heldStep() {
            boolean refresh = tick % 20 == 0;
            pearlSpin += Math.toRadians(PEARL_SPIN_DEGREES_PER_TICK);
            List<Held> list = new ArrayList<>(held.values());
            int pearlCount = 0;
            for (Held h : list) {
                if (h.phase == HeldPhase.PEARL) {
                    pearlCount++;
                }
            }
            int pearlIndex = 0;
            double max = RING_RADII[RING_RADII.length - 1] + 0.5;
            for (Held h : list) {
                Entity e = h.entity;
                if (!e.isValid() || (e instanceof LivingEntity le && le.isDead())) {
                    held.remove(e.getUniqueId());
                    continue;
                }
                Location l = e.getLocation();
                if (h.phase != HeldPhase.PEARL) {
                    double dx = l.getX() - origin.getX();
                    double dz = l.getZ() - origin.getZ();
                    if (dx * dx + dz * dz > max * max) {
                        release(h, true); // left the field: falls out and is no longer affected
                        continue;
                    }
                }
                if (h.living) {
                    e.setFallDistance(0.0f);
                    if (refresh) {
                        slowFall((LivingEntity) e, 60);
                    }
                }
                switch (h.phase) {
                    case RISE -> {
                        double[] hv = horizontal(h, l);
                        double remaining = h.apexY - l.getY();
                        if (remaining <= ARRIVE_EPS) {
                            h.phase = HeldPhase.HOVER;
                            e.setVelocity(new Vector(hv[0], 0.0, hv[1]));
                        } else {
                            double v = remaining >= FADE_BLOCKS ? RISE_SPEED : Math.max(0.05, RISE_SPEED * remaining / FADE_BLOCKS);
                            e.setVelocity(new Vector(hv[0], Math.min(v, remaining), hv[1]));
                        }
                    }
                    case HOVER -> {
                        double[] hv = horizontal(h, l);
                        if (frozen && !h.living) {
                            e.setVelocity(new Vector(0, 0, 0));
                        } else {
                            e.setVelocity(new Vector(hv[0], 0.0, hv[1]));
                        }
                    }
                    case SLAM -> {
                        horizontal(h, l);
                        h.slamTicks++;
                        e.setVelocity(new Vector(0.0, -SLAM_SPEED, 0.0));
                        if (h.slamTicks > 2 && (landed(e) || h.slamTicks > SLAM_TIMEOUT_TICKS)) {
                            if (e instanceof LivingEntity le) {
                                TrueDamage.deal(le, SLAM_DAMAGE, holder);
                            }
                            release(h, false);
                        }
                    }
                    case PEARL -> {
                        double angle = pearlSpin + Math.PI * 2 * pearlIndex / Math.max(1, pearlCount);
                        pearlIndex++;
                        Location hl = holder.getLocation();
                        e.teleport(new Location(world,
                                hl.getX() + Math.cos(angle) * PEARL_ORBIT_RADIUS,
                                hl.getY() + HEIGHT,
                                hl.getZ() + Math.sin(angle) * PEARL_ORBIT_RADIUS));
                        e.setVelocity(new Vector(0, 0, 0));
                    }
                }
            }
        }

        /** Horizontal velocity to keep: players are measured (their velocity is client side), the rest are read. */
        private double[] horizontal(Held h, Location l) {
            double vx;
            double vz;
            if (h.entity instanceof Player) {
                vx = (l.getX() - h.lastX) * 0.91;
                vz = (l.getZ() - h.lastZ) * 0.91;
            } else {
                Vector v = h.entity.getVelocity();
                vx = v.getX();
                vz = v.getZ();
            }
            h.lastX = l.getX();
            h.lastZ = l.getZ();
            double length = Math.sqrt(vx * vx + vz * vz);
            if (length > 1.0) {
                vx /= length;
                vz /= length;
            }
            return new double[] {vx, vz};
        }

        private boolean landed(Entity e) {
            if (e.isOnGround()) {
                return true;
            }
            Block below = e.getLocation().subtract(0.0, 0.2, 0.0).getBlock();
            return !below.isPassable();
        }

        private void release(Held h, boolean slowFall) {
            held.remove(h.entity.getUniqueId());
            Entity e = h.entity;
            if (!e.isValid()) {
                return;
            }
            if (!(e instanceof Player)) {
                e.setGravity(true);
            }
            if (h.pearl) {
                e.setVelocity(new Vector(0.0, -0.1, 0.0));
            }
            if (slowFall && e instanceof LivingEntity le) {
                slowFall(le, 100);
            }
        }

        void finish() {
            if (finished) {
                return;
            }
            finished = true;
            frozen = false;
            if (task != null) {
                task.cancel();
            }
            for (Totem t : totems) {
                t.remove();
            }
            for (Held h : new ArrayList<>(held.values())) {
                release(h, true);
            }
            active.remove(this);
        }
    }

    /** Moves an entity up to {@code distance} blocks along {@code direction}, stopping short of solid blocks. */
    private static void shove(LivingEntity entity, Vector direction, double distance) {
        if (distance <= 0.0 || direction.lengthSquared() < 1.0E-9) {
            return;
        }
        Vector dir = direction.clone().normalize();
        Location base = entity.getLocation();
        World world = base.getWorld();
        Location center = base.clone().add(0.0, entity.getHeight() / 2.0, 0.0);
        double allowed = distance;
        RayTraceResult hit = world.rayTraceBlocks(center, dir, distance + 0.6, FluidCollisionMode.NEVER, true);
        if (hit != null) {
            allowed = Math.max(0.0, Math.min(distance, hit.getHitPosition().distance(center.toVector()) - 0.6));
        }
        int blocksHigh = (int) Math.ceil(entity.getHeight());
        for (double step = allowed; step > 0.1; step -= 0.5) {
            Location dest = base.clone().add(dir.clone().multiply(step));
            boolean fits = true;
            for (int i = 0; i < blocksHigh; i++) {
                if (!dest.clone().add(0.0, i, 0.0).getBlock().isPassable()) {
                    fits = false;
                    break;
                }
            }
            if (fits) {
                if (entity.isInsideVehicle()) {
                    entity.leaveVehicle();
                }
                entity.teleport(dest);
                return;
            }
        }
    }
}
