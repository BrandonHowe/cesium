package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.vertex.VertexFormatElement.EnumUsage;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;

/**
 * OptiFine reaches Forge's per-object render hooks through reflection, with an
 * argument array and boxed values on every call. These entry points take the
 * same arguments and make the same virtual call directly, so an override in
 * any mod still runs. Each one first confirms that OptiFine resolved exactly
 * the expected Forge method, and otherwise hands the unchanged arguments to
 * the original OptiFine method. Failures go through OptiFine's own handler.
 *
 * Most call sites pass their values unpacked. Those entry points make the
 * same checks and build OptiFine's argument array only when the original
 * method, an event with a listener or the failure handler needs it.
 */
public final class ForgeCalls {
    private static final int ENTITY_PASS = 0, TILE_PASS = 1, TILE_BOX = 2, TILE_FAST = 3, PRE_DRAW = 4, POST_DRAW = 5,
            ARMOR = 6, ITEM_MODEL = 7, CAMERA_TRANSFORMS = 8;
    private static final MethodType CALL = MethodType.methodType(Object.class, Object.class, Object.class, Object[].class);
    private static final MethodHandle RESOLVED, RESOLVED_CTOR, FAILED, CALL_BOOLEAN, CALL_OBJECT, CALL_STATIC_OBJECT,
            CALL_VOID, CALL_STRING, POST;
    private static final Method[] EXPECTED = new Method[9], SEEN = new Method[9];
    private static final Constructor<?>[] EXPECTED_CTORS = new Constructor<?>[4], SEEN_CTORS = new Constructor<?>[4];
    private static final boolean DIRECT_EVENTS;
    private static final MethodHandle ENTITY_PASS_CALL, TILE_PASS_CALL, TILE_BOX_CALL, TILE_FAST_CALL, PRE_DRAW_CALL,
            POST_DRAW_CALL, ARMOR_CALL, ITEM_MODEL_CALL, CAMERA_TRANSFORMS_CALL;
    private static long direct, original, skipped, posted, directEvents;

    // Package-private test hooks (null in production).
    static MethodHandle testCtorResolver;
    static MethodHandle testPostFallback;

    static {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle resolved = null, resolvedCtor = null, failed = null, callBoolean = null, callObject = null,
                callStaticObject = null, callVoid = null, post = null, callString = null;
        try {
            ClassLoader loader = ForgeCalls.class.getClassLoader();
            Class<?> reflector = Class.forName("net.optifine.reflect.Reflector", true, loader);
            Class<?> method = Class.forName("net.optifine.reflect.ReflectorMethod", true, loader);
            Class<?> constructor = Class.forName("net.optifine.reflect.ReflectorConstructor", true, loader);
            callBoolean = lookup.unreflect(reflector.getMethod("callBoolean", Object.class, method, Object[].class))
                    .asFixedArity().asType(CALL.changeReturnType(boolean.class));
            callObject = lookup.unreflect(reflector.getMethod("call", Object.class, method, Object[].class))
                    .asFixedArity().asType(CALL);
            callStaticObject = lookup.unreflect(reflector.getMethod("call", method, Object[].class))
                    .asFixedArity().asType(MethodType.methodType(Object.class, Object.class, Object[].class));
            callVoid = lookup.unreflect(reflector.getMethod("callVoid", Object.class, method, Object[].class))
                    .asFixedArity().asType(CALL.changeReturnType(void.class));
            callString = lookup.unreflect(reflector.getMethod("callString", method, Object[].class))
                    .asFixedArity().asType(MethodType.methodType(String.class, Object.class, Object[].class));
            post = lookup.unreflect(reflector.getMethod("postForgeBusEvent", constructor, Object[].class))
                    .asFixedArity().asType(MethodType.methodType(boolean.class, Object.class, Object[].class));
            MethodHandle target = lookup.unreflect(method.getMethod("getTargetMethod"))
                    .asType(MethodType.methodType(Method.class, Object.class));
            try {
                resolvedCtor = lookup.unreflect(constructor.getMethod("getTargetConstructor"))
                        .asType(MethodType.methodType(Constructor.class, Object.class));
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
                resolvedCtor = null;
            }
            Method handler = reflector.getDeclaredMethod("handleException", Throwable.class, Object.class, method,
                    Object[].class);
            handler.setAccessible(true);
            failed = lookup.unreflect(handler).asFixedArity().asType(MethodType.methodType(void.class,
                    Throwable.class, Object.class, Object.class, Object[].class));
            resolved = target;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            resolved = resolvedCtor = failed = null;
        }
        RESOLVED = resolved;
        RESOLVED_CTOR = resolvedCtor;
        FAILED = failed;
        CALL_BOOLEAN = callBoolean;
        CALL_OBJECT = callObject;
        CALL_STATIC_OBJECT = callStaticObject;
        CALL_VOID = callVoid;
        CALL_STRING = callString;
        POST = post;
        boolean directAllowed = !Boolean.getBoolean("nativeterrain.noDirectCalls");
        boolean enabled = resolved != null && directAllowed;
        DIRECT_EVENTS = directAllowed;
        if (directAllowed) {
            EXPECTED_CTORS[Events.LIVING_PRE] = findCtor(RenderLivingEvent.Pre.class);
            EXPECTED_CTORS[Events.LIVING_POST] = findCtor(RenderLivingEvent.Post.class);
            EXPECTED_CTORS[Events.SPECIALS_PRE] = findCtor(RenderLivingEvent.Specials.Pre.class);
            EXPECTED_CTORS[Events.SPECIALS_POST] = findCtor(RenderLivingEvent.Specials.Post.class);
        }
        ENTITY_PASS_CALL = enabled ? find(lookup, ENTITY_PASS, Entity.class, "shouldRenderInPass",
                MethodType.methodType(boolean.class, Entity.class, int.class), int.class) : null;
        TILE_PASS_CALL = enabled ? find(lookup, TILE_PASS, TileEntity.class, "shouldRenderInPass",
                MethodType.methodType(boolean.class, TileEntity.class, int.class), int.class) : null;
        TILE_BOX_CALL = enabled ? find(lookup, TILE_BOX, TileEntity.class, "getRenderBoundingBox",
                MethodType.methodType(Object.class, TileEntity.class)) : null;
        TILE_FAST_CALL = enabled ? find(lookup, TILE_FAST, TileEntity.class, "hasFastRenderer",
                MethodType.methodType(boolean.class, TileEntity.class)) : null;
        MethodType draw = MethodType.methodType(void.class, EnumUsage.class, VertexFormat.class, int.class,
                int.class, ByteBuffer.class);
        PRE_DRAW_CALL = enabled ? find(lookup, PRE_DRAW, EnumUsage.class, "preDraw", draw,
                VertexFormat.class, int.class, int.class, ByteBuffer.class) : null;
        POST_DRAW_CALL = enabled ? find(lookup, POST_DRAW, EnumUsage.class, "postDraw", draw,
                VertexFormat.class, int.class, int.class, ByteBuffer.class) : null;
        ARMOR_CALL = enabled ? find(lookup, ARMOR, ForgeHooksClient.class, "getArmorTexture",
                MethodType.methodType(String.class, Entity.class, ItemStack.class, String.class, int.class,
                        String.class), Entity.class, ItemStack.class, String.class, int.class, String.class) : null;
        ITEM_MODEL_CALL = enabled ? find(lookup, ITEM_MODEL, Item.class, "getModel",
                MethodType.methodType(Object.class, Item.class, ItemStack.class, EntityPlayer.class, int.class),
                ItemStack.class, EntityPlayer.class, int.class) : null;
        CAMERA_TRANSFORMS_CALL = enabled ? find(lookup, CAMERA_TRANSFORMS, ForgeHooksClient.class,
                "handleCameraTransforms", MethodType.methodType(Object.class, IBakedModel.class, TransformType.class),
                IBakedModel.class, TransformType.class) : null;
    }

    private static MethodHandle find(MethodHandles.Lookup lookup, int kind, Class<?> owner, String name,
                                     MethodType type, Class<?>... parameters) {
        try {
            Method method = owner.getMethod(name, parameters);
            MethodHandle handle = lookup.unreflect(method).asType(type);
            EXPECTED[kind] = method;
            return handle;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return null;
        }
    }

    private static Constructor<?> findCtor(Class<?> owner) {
        try {
            return owner.getConstructor(EntityLivingBase.class, RendererLivingEntity.class,
                    double.class, double.class, double.class);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return null;
        }
    }

    // OptiFine resolves a constructor on first use and can deactivate it.
    private static boolean resolvedCtor(int kind, Object constructor) {
        MethodHandle resolver = testCtorResolver != null ? testCtorResolver : RESOLVED_CTOR;
        if (resolver == null || constructor == null || EXPECTED_CTORS[kind] == null) return false;
        Constructor<?> actual;
        try {
            actual = (Constructor<?>) resolver.invokeExact(constructor);
        } catch (Throwable e) {
            return false;
        }
        if (actual == null) return false;
        if (actual == SEEN_CTORS[kind]) return true;
        if (!actual.equals(EXPECTED_CTORS[kind])) return false;
        SEEN_CTORS[kind] = actual;
        return true;
    }

    // OptiFine resolves a method by name on first use and can deactivate it.
    private static boolean resolved(int kind, Object method) {
        Method actual;
        try {
            actual = (Method) RESOLVED.invokeExact(method);
        } catch (Throwable e) {
            return false;
        }
        if (actual == null) return false;
        if (actual == SEEN[kind]) return true;
        if (!actual.equals(EXPECTED[kind])) return false;
        SEEN[kind] = actual;
        return true;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException raise(Throwable failure) throws T {
        throw (T) failure;
    }

    // Reflection reports a failure of the called method in this wrapper.
    // OptiFine rethrows an unchecked exception and logs anything else.
    private static void failed(Throwable failure, Object target, Object method, Object[] args) {
        try {
            FAILED.invokeExact((Throwable) new InvocationTargetException(failure), target, method, args);
        } catch (Throwable next) {
            throw ForgeCalls.<RuntimeException>raise(next);
        }
    }

    private static boolean originalBoolean(Object target, Object method, Object[] args) {
        ++original;
        try {
            return (boolean) CALL_BOOLEAN.invokeExact(target, method, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static boolean entityPass(Object target, Object method, Object[] args) {
        if (ENTITY_PASS_CALL != null && target instanceof Entity && args != null && args.length == 1
                && args[0] instanceof Integer && resolved(ENTITY_PASS, method)) {
            ++direct;
            try {
                return (boolean) ENTITY_PASS_CALL.invokeExact((Entity) target, ((Integer) args[0]).intValue());
            } catch (Throwable e) {
                failed(e, target, method, args);
                return false;
            }
        }
        return originalBoolean(target, method, args);
    }

    public static boolean tilePass(Object target, Object method, Object[] args) {
        if (TILE_PASS_CALL != null && target instanceof TileEntity && args != null && args.length == 1
                && args[0] instanceof Integer && resolved(TILE_PASS, method)) {
            ++direct;
            try {
                return (boolean) TILE_PASS_CALL.invokeExact((TileEntity) target, ((Integer) args[0]).intValue());
            } catch (Throwable e) {
                failed(e, target, method, args);
                return false;
            }
        }
        return originalBoolean(target, method, args);
    }

    public static boolean tileFast(Object target, Object method, Object[] args) {
        if (TILE_FAST_CALL != null && target instanceof TileEntity && args != null && args.length == 0
                && resolved(TILE_FAST, method)) {
            ++direct;
            try {
                return (boolean) TILE_FAST_CALL.invokeExact((TileEntity) target);
            } catch (Throwable e) {
                failed(e, target, method, args);
                return false;
            }
        }
        return originalBoolean(target, method, args);
    }

    public static Object tileBox(Object target, Object method, Object[] args) {
        if (TILE_BOX_CALL != null && target instanceof TileEntity && args != null && args.length == 0
                && resolved(TILE_BOX, method)) {
            ++direct;
            try {
                return (Object) TILE_BOX_CALL.invokeExact((TileEntity) target);
            } catch (Throwable e) {
                failed(e, target, method, args);
                return null;
            }
        }
        ++original;
        try {
            return (Object) CALL_OBJECT.invokeExact(target, method, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static boolean entityPass(Object target, Object method, int pass) {
        if (ENTITY_PASS_CALL != null && target instanceof Entity && resolved(ENTITY_PASS, method)) {
            ++direct;
            try {
                return (boolean) ENTITY_PASS_CALL.invokeExact((Entity) target, pass);
            } catch (Throwable e) {
                failed(e, target, method, new Object[] {pass});
                return false;
            }
        }
        return originalBoolean(target, method, new Object[] {pass});
    }

    public static boolean tilePass(Object target, Object method, int pass) {
        if (TILE_PASS_CALL != null && target instanceof TileEntity && resolved(TILE_PASS, method)) {
            ++direct;
            try {
                return (boolean) TILE_PASS_CALL.invokeExact((TileEntity) target, pass);
            } catch (Throwable e) {
                failed(e, target, method, new Object[] {pass});
                return false;
            }
        }
        return originalBoolean(target, method, new Object[] {pass});
    }

    public static boolean tileFast(Object target, Object method) {
        if (TILE_FAST_CALL != null && target instanceof TileEntity && resolved(TILE_FAST, method)) {
            ++direct;
            try {
                return (boolean) TILE_FAST_CALL.invokeExact((TileEntity) target);
            } catch (Throwable e) {
                failed(e, target, method, new Object[0]);
                return false;
            }
        }
        return originalBoolean(target, method, new Object[0]);
    }

    public static Object tileBox(Object target, Object method) {
        if (TILE_BOX_CALL != null && target instanceof TileEntity && resolved(TILE_BOX, method)) {
            ++direct;
            try {
                return (Object) TILE_BOX_CALL.invokeExact((TileEntity) target);
            } catch (Throwable e) {
                failed(e, target, method, new Object[0]);
                return null;
            }
        }
        return tileBox(target, method, new Object[0]);
    }

    // Forge's static hook asks the armor item for a texture name. A null is
    // a valid argument to it, so only a value of the wrong type goes back.
    public static String armorTexture(Object method, Object entity, Object stack, Object name, int slot, Object type) {
        if (ARMOR_CALL != null && (entity == null || entity instanceof Entity)
                && (stack == null || stack instanceof ItemStack) && (name == null || name instanceof String)
                && (type == null || type instanceof String) && resolved(ARMOR, method)) {
            ++direct;
            try {
                return (String) ARMOR_CALL.invokeExact((Entity) entity, (ItemStack) stack, (String) name, slot,
                        (String) type);
            } catch (Throwable e) {
                failed(e, null, method, new Object[] {entity, stack, name, slot, type});
                return null;
            }
        }
        ++original;
        try {
            return (String) CALL_STRING.invokeExact(method, new Object[] {entity, stack, name, slot, type});
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static Object itemModel(Object target, Object method, Object[] args) {
        if (ITEM_MODEL_CALL != null && target instanceof Item && args != null && args.length == 3
                && (args[0] == null || args[0] instanceof ItemStack)
                && (args[1] == null || args[1] instanceof EntityPlayer)
                && args[2] instanceof Integer && resolved(ITEM_MODEL, method)) {
            ++direct;
            try {
                return (Object) ITEM_MODEL_CALL.invokeExact((Item) target, (ItemStack) args[0],
                        (EntityPlayer) args[1], ((Integer) args[2]).intValue());
            } catch (Throwable e) {
                failed(e, target, method, args);
                return null;
            }
        }
        ++original;
        try {
            return (Object) CALL_OBJECT.invokeExact(target, method, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static Object itemModel(Object target, Object method, Object stack, Object player, int useRemaining) {
        if (ITEM_MODEL_CALL != null && target instanceof Item
                && (stack == null || stack instanceof ItemStack)
                && (player == null || player instanceof EntityPlayer)
                && resolved(ITEM_MODEL, method)) {
            ++direct;
            try {
                return (Object) ITEM_MODEL_CALL.invokeExact((Item) target, (ItemStack) stack,
                        (EntityPlayer) player, useRemaining);
            } catch (Throwable e) {
                failed(e, target, method, new Object[] {stack, player, useRemaining});
                return null;
            }
        }
        return itemModel(target, method, new Object[] {stack, player, useRemaining});
    }

    public static Object cameraTransforms(Object method, Object[] args) {
        if (CAMERA_TRANSFORMS_CALL != null && args != null && args.length == 2
                && (args[0] == null || args[0] instanceof IBakedModel)
                && (args[1] == null || args[1] instanceof TransformType)
                && resolved(CAMERA_TRANSFORMS, method)) {
            ++direct;
            try {
                return (Object) CAMERA_TRANSFORMS_CALL.invokeExact((IBakedModel) args[0], (TransformType) args[1]);
            } catch (Throwable e) {
                failed(e, null, method, args);
                return null;
            }
        }
        ++original;
        try {
            return (Object) CALL_STATIC_OBJECT.invokeExact(method, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static Object cameraTransforms(Object method, Object model, Object transform) {
        if (CAMERA_TRANSFORMS_CALL != null
                && (model == null || model instanceof IBakedModel)
                && (transform == null || transform instanceof TransformType)
                && resolved(CAMERA_TRANSFORMS, method)) {
            ++direct;
            try {
                return (Object) CAMERA_TRANSFORMS_CALL.invokeExact((IBakedModel) model, (TransformType) transform);
            } catch (Throwable e) {
                failed(e, null, method, new Object[] {model, transform});
                return null;
            }
        }
        return cameraTransforms(method, new Object[] {model, transform});
    }

    private static boolean drawArguments(Object target, Object[] args) {
        return target instanceof EnumUsage && args != null && args.length == 4 && args[0] instanceof VertexFormat
                && args[1] instanceof Integer && args[2] instanceof Integer && args[3] instanceof ByteBuffer;
    }

    private static void originalVoid(Object target, Object method, Object[] args) {
        ++original;
        try {
            CALL_VOID.invokeExact(target, method, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    public static void preDraw(Object target, Object method, Object[] args) {
        if (PRE_DRAW_CALL != null && drawArguments(target, args) && resolved(PRE_DRAW, method)) {
            ++direct;
            try {
                PRE_DRAW_CALL.invokeExact((EnumUsage) target, (VertexFormat) args[0], ((Integer) args[1]).intValue(),
                        ((Integer) args[2]).intValue(), (ByteBuffer) args[3]);
            } catch (Throwable e) {
                failed(e, target, method, args);
            }
            return;
        }
        originalVoid(target, method, args);
    }

    public static void postDraw(Object target, Object method, Object[] args) {
        if (POST_DRAW_CALL != null && drawArguments(target, args) && resolved(POST_DRAW, method)) {
            ++direct;
            try {
                POST_DRAW_CALL.invokeExact((EnumUsage) target, (VertexFormat) args[0], ((Integer) args[1]).intValue(),
                        ((Integer) args[2]).intValue(), (ByteBuffer) args[3]);
            } catch (Throwable e) {
                failed(e, target, method, args);
            }
            return;
        }
        originalVoid(target, method, args);
    }

    public static void preDraw(Object target, Object method, Object format, int element, int stride, Object buffer) {
        if (PRE_DRAW_CALL != null && target instanceof EnumUsage && format instanceof VertexFormat
                && buffer instanceof ByteBuffer && resolved(PRE_DRAW, method)) {
            ++direct;
            try {
                PRE_DRAW_CALL.invokeExact((EnumUsage) target, (VertexFormat) format, element, stride,
                        (ByteBuffer) buffer);
            } catch (Throwable e) {
                failed(e, target, method, new Object[] {format, element, stride, buffer});
            }
            return;
        }
        originalVoid(target, method, new Object[] {format, element, stride, buffer});
    }

    public static void postDraw(Object target, Object method, Object format, int element, int stride, Object buffer) {
        if (POST_DRAW_CALL != null && target instanceof EnumUsage && format instanceof VertexFormat
                && buffer instanceof ByteBuffer && resolved(POST_DRAW, method)) {
            ++direct;
            try {
                POST_DRAW_CALL.invokeExact((EnumUsage) target, (VertexFormat) format, element, stride,
                        (ByteBuffer) buffer);
            } catch (Throwable e) {
                failed(e, target, method, new Object[] {format, element, stride, buffer});
            }
            return;
        }
        originalVoid(target, method, new Object[] {format, element, stride, buffer});
    }

    // Posting an event that has no listener on the Forge bus only builds it.
    // Delegate idle detection to the per-frame Events latch, and construct
    // active RenderLivingEvent subclasses directly to avoid boxing doubles,
    // Object[] varargs, and reflective Constructor.newInstance calls.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean postDirect(int kind, EntityLivingBase entity, RendererLivingEntity renderer,
                                      double x, double y, double z) {
        ++posted;
        ++directEvents;
        switch (kind) {
            case Events.LIVING_PRE:
                return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Pre(entity, renderer, x, y, z));
            case Events.LIVING_POST:
                return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Post(entity, renderer, x, y, z));
            case Events.SPECIALS_PRE:
                return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Specials.Pre(entity, renderer, x, y, z));
            case Events.SPECIALS_POST:
                return MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Specials.Post(entity, renderer, x, y, z));
            default:
                throw new IllegalArgumentException("Unknown RenderLivingEvent kind " + kind);
        }
    }

    private static boolean postReflective(Object constructor, Object[] args) {
        ++posted;
        MethodHandle postHandle = testPostFallback != null ? testPostFallback : POST;
        try {
            return (boolean) postHandle.invokeExact(constructor, args);
        } catch (Throwable e) {
            throw ForgeCalls.<RuntimeException>raise(e);
        }
    }

    private static boolean post(int kind, Object constructor, Object[] args) {
        if (Events.idle(kind)) {
            ++skipped;
            return false;
        }
        if (DIRECT_EVENTS && args != null && args.length == 5
                && (args[0] == null || args[0] instanceof EntityLivingBase)
                && (args[1] == null || args[1] instanceof RendererLivingEntity)
                && args[2] instanceof Double && args[3] instanceof Double && args[4] instanceof Double
                && resolvedCtor(kind, constructor)) {
            return postDirect(kind, (EntityLivingBase) args[0], (RendererLivingEntity<?>) args[1],
                    ((Double) args[2]).doubleValue(), ((Double) args[3]).doubleValue(),
                    ((Double) args[4]).doubleValue());
        }
        return postReflective(constructor, args);
    }

    public static boolean livingPre(Object constructor, Object[] args) { return post(Events.LIVING_PRE, constructor, args); }
    public static boolean livingPost(Object constructor, Object[] args) { return post(Events.LIVING_POST, constructor, args); }
    public static boolean specialsPre(Object constructor, Object[] args) { return post(Events.SPECIALS_PRE, constructor, args); }
    public static boolean specialsPost(Object constructor, Object[] args) {
        boolean result = post(Events.SPECIALS_POST, constructor, args);
        if (args != null && args.length == 5 && args[0] != null
                && args[2] instanceof Double && args[3] instanceof Double && args[4] instanceof Double) {
            Events.firePlayerSpecialsPost(args[0], ((Double) args[2]).doubleValue(),
                    ((Double) args[3]).doubleValue(), ((Double) args[4]).doubleValue());
        }
        return result;
    }

    private static boolean post(int kind, Object constructor, Object entity, Object renderer, double x, double y,
                                double z) {
        if (Events.idle(kind)) {
            ++skipped;
            return false;
        }
        if (DIRECT_EVENTS
                && (entity == null || entity instanceof EntityLivingBase)
                && (renderer == null || renderer instanceof RendererLivingEntity)
                && resolvedCtor(kind, constructor)) {
            return postDirect(kind, (EntityLivingBase) entity, (RendererLivingEntity<?>) renderer, x, y, z);
        }
        return postReflective(constructor, new Object[] {entity, renderer, x, y, z});
    }

    public static boolean livingPre(Object constructor, Object entity, Object renderer, double x, double y, double z) {
        return post(Events.LIVING_PRE, constructor, entity, renderer, x, y, z);
    }

    public static boolean livingPost(Object constructor, Object entity, Object renderer, double x, double y, double z) {
        return post(Events.LIVING_POST, constructor, entity, renderer, x, y, z);
    }

    public static boolean specialsPre(Object constructor, Object entity, Object renderer, double x, double y,
                                      double z) {
        return post(Events.SPECIALS_PRE, constructor, entity, renderer, x, y, z);
    }

    public static boolean specialsPost(Object constructor, Object entity, Object renderer, double x, double y,
                                       double z) {
        boolean result = post(Events.SPECIALS_POST, constructor, entity, renderer, x, y, z);
        Events.firePlayerSpecialsPost(entity, x, y, z);
        return result;
    }

    static long directEventsCount() { return directEvents; }
    static long skippedEventsCount() { return skipped; }
    static long postedEventsCount() { return posted; }

    static void report() {
        if (direct + original + skipped + posted != 0)
            System.out.println("[Native Terrain] direct Forge calls=" + direct + " reflective=" + original
                    + " idle events=" + skipped + " posted=" + posted
                    + (directEvents != 0 ? " (direct=" + directEvents + ")" : ""));
        direct = original = skipped = posted = directEvents = 0;
    }

    private ForgeCalls() {}
}
