package terrain.vulkan;

import com.google.common.collect.Multimap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.SkinManager;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.util.ResourceLocation;

/**
 * Identity-keyed lookup caches for player skulls, skull head items, and
 * banners:
 * - TileEntitySkullRenderer: GameProfile identity -> ResourceLocation,
 *   invalidated on TextureManager epoch change with staggered 256-frame
 *   revalidation (every frame in Vulkan.audit()) to keep SkinManager's
 *   15-second Guava cache warm.
 * - LayerCustomHead: NBTTagCompound identity -> parsed GameProfile.
 * - TileEntityBannerRenderer: banner pattern-resource String identity ->
 *   TimedBannerTexture entry while preserving vanilla systemTime updates and
 *   eviction behavior.
 */
public final class Skulls {
    private static final boolean DISABLED = Boolean.getBoolean("nativeterrain.noSkullCache");
    private static final int LIMIT = 512;

    // Resolve authlib-typed Minecraft methods via MethodHandles because authlib
    // is provided by the game runtime, not the compile-time SRG classpath.
    private static final Object SKIN_TYPE;
    private static final MethodHandle SKIN_MAP;
    private static final MethodHandle LOAD_SKIN;
    private static final MethodHandle PROFILE_UUID;
    private static final MethodHandle READ_PROFILE;
    private static final MethodHandle PROFILE_ID;
    private static final MethodHandle PROFILE_NAME;
    private static final MethodHandle PROFILE_PROPS;
    private static final MethodHandle PROP_NAME;
    private static final MethodHandle PROP_VALUE;
    private static final MethodHandle PROP_SIG;

    static {
        Object skinType = null;
        MethodHandle skinMap = null, loadSkin = null, profileUuid = null, readProfile = null;
        MethodHandle profileId = null, profileName = null, profileProps = null;
        MethodHandle propName = null, propValue = null, propSig = null;
        try {
            ClassLoader loader = Skulls.class.getClassLoader();
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> gp = Class.forName("com.mojang.authlib.GameProfile", false, loader);
            Class<?> prop = Class.forName("com.mojang.authlib.properties.Property", false, loader);
            Class<?> mpt = Class.forName("com.mojang.authlib.minecraft.MinecraftProfileTexture", false, loader);
            Class<?> mptType = Class.forName("com.mojang.authlib.minecraft.MinecraftProfileTexture$Type", false, loader);
            Field skinField = mptType.getField("SKIN");
            skinType = skinField.get(null);

            Method mMap = SkinManager.class.getMethod("func_152788_a", gp);
            skinMap = lookup.unreflect(mMap).asType(MethodType.methodType(Map.class, SkinManager.class, Object.class));

            Method mLoad = SkinManager.class.getMethod("func_152792_a", mpt, mptType);
            loadSkin = lookup.unreflect(mLoad).asType(
                    MethodType.methodType(ResourceLocation.class, SkinManager.class, Object.class, Object.class));

            Method mUuid = EntityPlayer.class.getMethod("func_146094_a", gp);
            profileUuid = lookup.unreflect(mUuid).asType(MethodType.methodType(UUID.class, Object.class));

            Method mRead = NBTUtil.class.getMethod("func_152459_a", NBTTagCompound.class);
            readProfile = lookup.unreflect(mRead).asType(MethodType.methodType(Object.class, NBTTagCompound.class));

            profileId = lookup.unreflect(gp.getMethod("getId"))
                    .asType(MethodType.methodType(Object.class, Object.class));
            profileName = lookup.unreflect(gp.getMethod("getName"))
                    .asType(MethodType.methodType(Object.class, Object.class));
            profileProps = lookup.unreflect(gp.getMethod("getProperties"))
                    .asType(MethodType.methodType(Object.class, Object.class));
            propName = lookup.unreflect(prop.getMethod("getName"))
                    .asType(MethodType.methodType(Object.class, Object.class));
            propValue = lookup.unreflect(prop.getMethod("getValue"))
                    .asType(MethodType.methodType(Object.class, Object.class));
            propSig = lookup.unreflect(prop.getMethod("getSignature"))
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            skinType = null;
            skinMap = loadSkin = profileUuid = readProfile = null;
            profileId = profileName = profileProps = null;
            propName = propValue = propSig = null;
        }
        SKIN_TYPE = skinType;
        SKIN_MAP = skinMap;
        LOAD_SKIN = loadSkin;
        PROFILE_UUID = profileUuid;
        READ_PROFILE = readProfile;
        PROFILE_ID = profileId;
        PROFILE_NAME = profileName;
        PROFILE_PROPS = profileProps;
        PROP_NAME = propName;
        PROP_VALUE = propValue;
        PROP_SIG = propSig;
    }

    private static final IdentityHashMap<Object, SkullEntry> skullCache = new IdentityHashMap<>(64);
    private static final IdentityHashMap<NBTTagCompound, ProfileEntry> profileCache = new IdentityHashMap<>(64);
    private static final IdentityHashMap<String, Object> bannerCache = new IdentityHashMap<>(128);

    private static Map<?, ?> lastBannerMap;
    private static int lastBannerSize;
    private static int nextSalt;

    private static long skullHits, skullMisses, skullAuditChecks;
    private static long profileHits, profileMisses, profileAuditChecks;
    private static long bannerHits, bannerMisses, bannerAuditChecks;

    private static final class SkullEntry {
        ResourceLocation location;
        int texEpoch;
        int revalidateFrame;
        final int salt;

        SkullEntry(int salt) {
            this.salt = salt;
        }
    }

    private static final class ProfileEntry {
        Object profile;
        int revalidateFrame;
        final int salt;

        ProfileEntry(Object profile, int salt, int frame) {
            this.profile = profile;
            this.salt = salt;
            this.revalidateFrame = frame;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException raise(Throwable t) throws T {
        throw (T) t;
    }

    private static ResourceLocation resolveFresh(Object profile) {
        try {
            SkinManager skins = Minecraft.func_71410_x().func_152342_ad();
            Map<?, ?> map = (Map<?, ?>) SKIN_MAP.invokeExact(skins, profile);
            if (map.containsKey(SKIN_TYPE)) {
                return (ResourceLocation) LOAD_SKIN.invokeExact(skins, map.get(SKIN_TYPE), SKIN_TYPE);
            }
            UUID uuid = (UUID) PROFILE_UUID.invokeExact(profile);
            return DefaultPlayerSkin.func_177334_a(uuid);
        } catch (Throwable t) {
            throw Skulls.<RuntimeException>raise(t);
        }
    }

    /** Returns null when disabled/inactive so TileEntitySkullRenderer takes its stock path. */
    public static ResourceLocation resolveSkullTexture(Object profile) {
        if (DISABLED || !Vulkan.active() || profile == null || SKIN_MAP == null) return null;
        int epoch = Tiles.texEpoch();
        int frame = Vulkan.frameCount();
        SkullEntry entry = skullCache.get(profile);
        if (entry != null && entry.texEpoch == epoch) {
            boolean audit = Vulkan.audit();
            if (audit || (((frame + entry.salt) & 255) == 0 && entry.revalidateFrame != frame)) {
                entry.revalidateFrame = frame;
                ResourceLocation fresh = resolveFresh(profile);
                if (!Objects.equals(entry.location, fresh)) {
                    if (audit) {
                        throw new AssertionError("Stale skull texture for " + profile
                                + ": cached=" + entry.location + " fresh=" + fresh);
                    }
                    entry.location = fresh;
                } else if (audit) {
                    ++skullAuditChecks;
                }
                entry.texEpoch = Tiles.texEpoch();
            }
            ++skullHits;
            return entry.location;
        }
        ResourceLocation fresh = resolveFresh(profile);
        int afterEpoch = Tiles.texEpoch();
        if (entry == null) {
            if (skullCache.size() >= LIMIT) skullCache.clear();
            entry = new SkullEntry(nextSalt++ & 255);
            skullCache.put(profile, entry);
        }
        entry.location = fresh;
        entry.texEpoch = afterEpoch;
        entry.revalidateFrame = frame;
        ++skullMisses;
        return fresh;
    }

    private static boolean propsEqual(Object paObj, Object pbObj) throws Throwable {
        if (paObj == pbObj) return true;
        if (!(paObj instanceof Multimap) || !(pbObj instanceof Multimap)) return Objects.equals(paObj, pbObj);
        Multimap<?, ?> pa = (Multimap<?, ?>) paObj;
        Multimap<?, ?> pb = (Multimap<?, ?>) pbObj;
        if (pa.size() != pb.size() || !pa.keySet().equals(pb.keySet())) return false;
        for (Object key : pa.keySet()) {
            @SuppressWarnings("unchecked")
            Collection<?> ca = ((Multimap<Object, Object>) pa).get(key);
            @SuppressWarnings("unchecked")
            Collection<?> cb = ((Multimap<Object, Object>) pb).get(key);
            if (ca.size() != cb.size()) return false;
            Iterator<?> ia = ca.iterator(), ib = cb.iterator();
            while (ia.hasNext()) {
                Object a = ia.next(), b = ib.next();
                if (!Objects.equals(PROP_NAME.invokeExact(a), PROP_NAME.invokeExact(b))
                        || !Objects.equals(PROP_VALUE.invokeExact(a), PROP_VALUE.invokeExact(b))
                        || !Objects.equals(PROP_SIG.invokeExact(a), PROP_SIG.invokeExact(b))) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean profilesEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (PROFILE_ID != null && PROFILE_NAME != null && PROFILE_PROPS != null && PROP_NAME != null) {
            try {
                return Objects.equals(PROFILE_ID.invokeExact(a), PROFILE_ID.invokeExact(b))
                        && Objects.equals(PROFILE_NAME.invokeExact(a), PROFILE_NAME.invokeExact(b))
                        && propsEqual(PROFILE_PROPS.invokeExact(a), PROFILE_PROPS.invokeExact(b));
            } catch (Throwable t) {
                return Objects.equals(a, b);
            }
        }
        return Objects.equals(a, b);
    }

    interface ProfileReader {
        Object read(NBTTagCompound tag);
    }

    private static final ProfileReader STOCK_READER = new ProfileReader() {
        @Override public Object read(NBTTagCompound tag) {
            try {
                return READ_PROFILE.invokeExact(tag);
            } catch (Throwable t) {
                throw Skulls.<RuntimeException>raise(t);
            }
        }
    };

    public static Object readProfile(NBTTagCompound tag) {
        if (READ_PROFILE == null) return null;
        if (DISABLED || !Vulkan.active() || tag == null) {
            return STOCK_READER.read(tag);
        }
        return readProfileUnchecked(tag, Vulkan.frameCount(), Vulkan.audit(), STOCK_READER);
    }

    /** Package-private helper directly testable without a live Vulkan or authlib runtime. */
    static Object readProfileUnchecked(NBTTagCompound tag, int frame, boolean audit, ProfileReader reader) {
        if (tag == null) return reader.read(null);
        ProfileEntry entry = profileCache.get(tag);
        if (entry != null) {
            if (audit || (((frame + entry.salt) & 255) == 0 && entry.revalidateFrame != frame)) {
                entry.revalidateFrame = frame;
                Object fresh = reader.read(tag);
                if (!profilesEqual(entry.profile, fresh)) {
                    if (audit) {
                        throw new AssertionError("Stale skull NBT profile: cached=" + entry.profile + " fresh=" + fresh);
                    }
                    entry.profile = fresh;
                } else if (audit) {
                    ++profileAuditChecks;
                }
            }
            ++profileHits;
            return entry.profile;
        }
        Object fresh = reader.read(tag);
        if (profileCache.size() >= LIMIT) profileCache.clear();
        profileCache.put(tag, new ProfileEntry(fresh, nextSalt++ & 255, frame));
        ++profileMisses;
        return fresh;
    }

    public static Object lookupBanner(Map<?, ?> designs, Object key) {
        if (DISABLED || !Vulkan.active() || designs == null || !(key instanceof String)) {
            return designs.get(key);
        }
        return lookupBannerUnchecked(designs, (String) key, Vulkan.audit());
    }

    /** Package-private helper directly testable without a live Vulkan context. */
    static Object lookupBannerUnchecked(Map<?, ?> designs, String key, boolean audit) {
        int size = designs.size();
        if (designs != lastBannerMap || size < lastBannerSize) {
            bannerCache.clear();
            lastBannerMap = designs;
            lastBannerSize = size;
        }
        Object cached = bannerCache.get(key);
        if (cached != null) {
            if (audit) {
                Object fresh = designs.get(key);
                if (cached != fresh) {
                    throw new AssertionError("Stale banner entry for " + key);
                }
                ++bannerAuditChecks;
            }
            ++bannerHits;
            return cached;
        }
        Object fresh = designs.get(key);
        if (fresh != null) {
            if (bannerCache.size() >= LIMIT) bannerCache.clear();
            bannerCache.put(key, fresh);
            lastBannerSize = designs.size();
        }
        ++bannerMisses;
        return fresh;
    }

    public static void invalidateBanners() {
        bannerCache.clear();
        lastBannerSize = 0;
    }

    static void clear() {
        skullCache.clear();
        profileCache.clear();
        bannerCache.clear();
        lastBannerMap = null;
        lastBannerSize = 0;
    }

    static void report() {
        if (skullHits + skullMisses != 0) {
            System.out.println("[Native Terrain] skull texture cache hits=" + skullHits
                    + " misses=" + skullMisses + " audit=" + skullAuditChecks);
        }
        if (profileHits + profileMisses != 0) {
            System.out.println("[Native Terrain] skull NBT profile cache hits=" + profileHits
                    + " misses=" + profileMisses + " audit=" + profileAuditChecks);
        }
        if (bannerHits + bannerMisses != 0) {
            System.out.println("[Native Terrain] banner lookup cache hits=" + bannerHits
                    + " misses=" + bannerMisses + " audit=" + bannerAuditChecks);
        }
        skullHits = skullMisses = skullAuditChecks = 0;
        profileHits = profileMisses = profileAuditChecks = 0;
        bannerHits = bannerMisses = bannerAuditChecks = 0;
    }

    private Skulls() {}
}
