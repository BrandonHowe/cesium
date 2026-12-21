package terrain.launch;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Bytecode hooks for Wave 1B block-entity dispatcher caches, fast
 * ResourceLocation texture lookups, sign text/mesh caching, and skull/banner
 * lookup caches. Each optimization is individually flag-gated and idempotent.
 */
final class TileHooks implements Opcodes {
    private static final String TILES = "terrain/vulkan/Tiles";
    private static final String SIGNS = "terrain/vulkan/Signs";
    private static final String SKULLS = "terrain/vulkan/Skulls";
    private static final String LABELS = "terrain/vulkan/Labels";
    private static final String ITEM_MESHES = "terrain/vulkan/ItemMeshes";
    private static final String END_PORTALS = "terrain/vulkan/EndPortals";
    private static final String SECTION_SEARCH = "terrain/client/SectionSearch";
    private static final String TILE_CACHE = TILES + "$TileCache";
    private static final String TEX_CACHE = TILES + "$TexCache";
    private static final String SIGN_CACHE = SIGNS + "$SignCache";

    private static final String TILE_ENTITY = "net/minecraft/tileentity/TileEntity";
    private static final String TILE_SIGN = "net/minecraft/tileentity/TileEntitySign";
    private static final String TILE_END_PORTAL = "net/minecraft/tileentity/TileEntityEndPortal";
    private static final String RESOURCE = "net/minecraft/util/ResourceLocation";
    private static final String BLOCK_POS = "net/minecraft/util/BlockPos";
    private static final String BLOCK = "net/minecraft/block/Block";
    private static final String AABB = "net/minecraft/util/AxisAlignedBB";
    private static final String FONT = "net/minecraft/client/gui/FontRenderer";
    private static final String WORLD = "net/minecraft/world/World";
    private static final String WORLD_CLIENT = "net/minecraft/client/multiplayer/WorldClient";
    private static final String CHUNK_PROVIDER_CLIENT = "net/minecraft/client/multiplayer/ChunkProviderClient";
    private static final String RENDER_GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String RENDER_HELPER = "net/minecraft/client/renderer/RenderHelper";
    private static final String TEX_MANAGER = "net/minecraft/client/renderer/texture/TextureManager";
    private static final String TE_DISPATCHER = "net/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher";
    private static final String TE_SIGN_RENDERER = "net/minecraft/client/renderer/tileentity/TileEntitySignRenderer";
    private static final String TE_SKULL_RENDERER = "net/minecraft/client/renderer/tileentity/TileEntitySkullRenderer";
    private static final String TE_BANNER_RENDERER = "net/minecraft/client/renderer/tileentity/TileEntityBannerRenderer";
    private static final String TE_END_PORTAL_RENDERER = "net/minecraft/client/renderer/tileentity/TileEntityEndPortalRenderer";
    private static final String TE_ITEM_RENDERER = "net/minecraft/client/renderer/tileentity/TileEntityItemStackRenderer";
    private static final String LAYER_HEAD = "net/minecraft/client/renderer/entity/layers/LayerCustomHead";

    private static final Set<String> TARGETS = new HashSet<>(Arrays.asList(
            "net.minecraft.tileentity.TileEntity",
            "net.minecraft.tileentity.TileEntitySign",
            "net.minecraft.util.ResourceLocation",
            "net.minecraft.client.renderer.texture.TextureManager",
            "net.minecraft.client.renderer.RenderHelper",
            "net.minecraft.client.renderer.RenderGlobal",
            "net.minecraft.client.multiplayer.WorldClient",
            "net.minecraft.client.multiplayer.ChunkProviderClient",
            "net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher",
            "net.minecraft.client.renderer.tileentity.TileEntitySignRenderer",
            "net.minecraft.client.renderer.tileentity.TileEntitySkullRenderer",
            "net.minecraft.client.renderer.tileentity.TileEntityBannerRenderer",
            "net.minecraft.client.renderer.tileentity.TileEntityEndPortalRenderer",
            "net.minecraft.client.renderer.tileentity.TileEntityItemStackRenderer",
            "net.minecraft.client.renderer.entity.layers.LayerCustomHead"));

    private TileHooks() {}

    static boolean targets(String mappedName) {
        return mappedName != null && TARGETS.contains(mappedName);
    }

    private static boolean alreadyPatched(ClassNode type) {
        if (type.interfaces.contains(TILE_CACHE) || type.interfaces.contains(TEX_CACHE)
                || type.interfaces.contains(SIGN_CACHE)) {
            return true;
        }
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    String owner = call.owner;
                    if (TILES.equals(owner) || SIGNS.equals(owner) || SKULLS.equals(owner)
                            || LABELS.equals(owner) || ITEM_MESHES.equals(owner) || END_PORTALS.equals(owner)
                            || (SECTION_SEARCH.equals(owner) && "chunkChanged".equals(call.name))) return true;
                }
            }
        }
        return false;
    }

    static boolean patch(ClassNode type) {
        if (alreadyPatched(type)) return false;
        boolean noLightDedupe = Boolean.getBoolean("nativeterrain.noTileLightDedupe");
        boolean noLightCache = Boolean.getBoolean("nativeterrain.noTileLightCache");
        boolean noBoxCache = Boolean.getBoolean("nativeterrain.noTileBoxCache");
        boolean noTexLookup = Boolean.getBoolean("nativeterrain.noTexLookupCache");
        boolean noSignCache = Boolean.getBoolean("nativeterrain.noSignCache");
        boolean noSkullCache = Boolean.getBoolean("nativeterrain.noSkullCache");
        boolean noLabels = Boolean.getBoolean("nativeterrain.noLabels");
        boolean noCustomHeadFast = Boolean.getBoolean("nativeterrain.noCustomHeadFast")
                || Boolean.getBoolean("nativeterrain.noItems");
        boolean noUnloadedColCache = Boolean.getBoolean("nativeterrain.noUnloadedColCache");
        boolean noEndPortalBatch = Boolean.getBoolean("nativeterrain.noEndPortalBatch");

        switch (type.name) {
            case TILE_ENTITY:
                return (!noLightCache || !noBoxCache) && patchTileEntity(type, !noBoxCache);
            case TILE_SIGN:
                return !noSignCache && patchTileEntitySign(type);
            case RESOURCE:
                return !noTexLookup && patchResourceLocation(type);
            case TEX_MANAGER:
                return (!noTexLookup || !noSkullCache || !noSignCache || !noLabels)
                        && patchTextureManager(type, !noTexLookup, !noLabels);
            case RENDER_HELPER:
                return !noLightDedupe && patchRenderHelper(type);
            case RENDER_GLOBAL:
                return ((!noLightCache || !noBoxCache) || !noEndPortalBatch)
                        && patchRenderGlobal(type, !noLightCache || !noBoxCache, !noEndPortalBatch);
            case WORLD_CLIENT:
                return ((!noLightCache || !noBoxCache) || !noUnloadedColCache)
                        && patchWorldClient(type, !noLightCache || !noBoxCache, !noUnloadedColCache);
            case CHUNK_PROVIDER_CLIENT:
                return !noUnloadedColCache && patchChunkProviderClient(type);
            case TE_DISPATCHER:
                return (!noLightDedupe || !noLightCache || !noBoxCache)
                        && patchDispatcher(type, !noLightDedupe, !noLightCache, !noLightCache || !noBoxCache);
            case TE_SIGN_RENDERER:
                return !noSignCache && patchSignRenderer(type);
            case TE_SKULL_RENDERER:
                return !noSkullCache && patchSkullRenderer(type);
            case TE_BANNER_RENDERER:
                return !noSkullCache && patchBannerRenderer(type);
            case TE_END_PORTAL_RENDERER:
                return !noEndPortalBatch && patchEndPortalRenderer(type);
            case TE_ITEM_RENDERER:
                return !noSkullCache && patchItemStackRenderer(type);
            case LAYER_HEAD:
                return (!noSkullCache || !noCustomHeadFast)
                        && patchLayerCustomHead(type, !noSkullCache, !noCustomHeadFast);
            default:
                return false;
        }
    }

    // ---- TileEntity: inject TileCache interface/fields + wrap getRenderBoundingBox() ----
    @SuppressWarnings("unchecked")
    private static boolean patchTileEntity(ClassNode type, boolean wrapBox) {
        type.interfaces.add(TILE_CACHE);
        addField(type, "nt$lightEpoch", "I");
        addField(type, "nt$lightVal", "I");
        addField(type, "nt$lightPos", "L" + BLOCK_POS + ";");
        addField(type, "nt$boxEpoch", "I");
        addField(type, "nt$boxMeta", "I");
        addField(type, "nt$boxBlock", "L" + BLOCK + ";");
        addField(type, "nt$boxPos", "L" + BLOCK_POS + ";");
        addField(type, "nt$boxVal", "L" + AABB + ";");
        addField(type, "nt$boxExtra", "Ljava/lang/Object;");

        addGetter(type, "nt$lightEpoch", "I", IRETURN);
        addGetter(type, "nt$lightVal", "I", IRETURN);
        addGetter(type, "nt$lightPos", "L" + BLOCK_POS + ";", ARETURN);

        MethodNode setLight = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$setLight",
                "(IIL" + BLOCK_POS + ";)V", null, null);
        setLight.instructions.add(new VarInsnNode(ALOAD, 0));
        setLight.instructions.add(new VarInsnNode(ILOAD, 1));
        setLight.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$lightEpoch", "I"));
        setLight.instructions.add(new VarInsnNode(ALOAD, 0));
        setLight.instructions.add(new VarInsnNode(ILOAD, 2));
        setLight.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$lightVal", "I"));
        setLight.instructions.add(new VarInsnNode(ALOAD, 0));
        setLight.instructions.add(new VarInsnNode(ALOAD, 3));
        setLight.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$lightPos", "L" + BLOCK_POS + ";"));
        setLight.instructions.add(new InsnNode(RETURN));
        type.methods.add(setLight);

        addGetter(type, "nt$boxEpoch", "I", IRETURN);
        addGetter(type, "nt$boxMeta", "I", IRETURN);
        addGetter(type, "nt$boxBlock", "L" + BLOCK + ";", ARETURN);
        addGetter(type, "nt$boxPos", "L" + BLOCK_POS + ";", ARETURN);
        addGetter(type, "nt$boxVal", "L" + AABB + ";", ARETURN);
        addGetter(type, "nt$boxExtra", "Ljava/lang/Object;", ARETURN);

        MethodNode setBox = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$setBox",
                "(IIL" + BLOCK + ";L" + BLOCK_POS + ";L" + AABB + ";Ljava/lang/Object;)V", null, null);
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ILOAD, 1));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxEpoch", "I"));
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ILOAD, 2));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxMeta", "I"));
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ALOAD, 3));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxBlock", "L" + BLOCK + ";"));
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ALOAD, 4));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxPos", "L" + BLOCK_POS + ";"));
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ALOAD, 5));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxVal", "L" + AABB + ";"));
        setBox.instructions.add(new VarInsnNode(ALOAD, 0));
        setBox.instructions.add(new VarInsnNode(ALOAD, 6));
        setBox.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$boxExtra", "Ljava/lang/Object;"));
        setBox.instructions.add(new InsnNode(RETURN));
        type.methods.add(setBox);

        if (wrapBox) {
            for (Object o : type.methods) {
                MethodNode m = (MethodNode) o;
                if ("getRenderBoundingBox".equals(m.name) && ("()L" + AABB + ";").equals(m.desc)
                        && (m.access & ACC_STATIC) == 0) {
                    for (AbstractInsnNode n : m.instructions.toArray()) {
                        if (n.getOpcode() == ARETURN) {
                            InsnList store = new InsnList();
                            store.add(new VarInsnNode(ALOAD, 0));
                            store.add(new InsnNode(SWAP));
                            store.add(new MethodInsnNode(INVOKESTATIC, TILES, "storeBox",
                                    "(L" + TILE_ENTITY + ";L" + AABB + ";)L" + AABB + ";", false));
                            m.instructions.insertBefore(n, store);
                        }
                    }
                    InsnList head = new InsnList();
                    LabelNode original = new LabelNode();
                    head.add(new VarInsnNode(ALOAD, 0));
                    head.add(new MethodInsnNode(INVOKESTATIC, TILES, "cachedBox",
                            "(L" + TILE_ENTITY + ";)L" + AABB + ";", false));
                    head.add(new InsnNode(DUP));
                    head.add(new JumpInsnNode(IFNULL, original));
                    head.add(new InsnNode(ARETURN));
                    head.add(original);
                    head.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{AABB}));
                    head.add(new InsnNode(POP));
                    m.instructions.insert(head);
                    break;
                }
            }
        }
        return true;
    }

    // ---- TileEntitySign: inject SignCache interface + nt$signCache field ----
    @SuppressWarnings("unchecked")
    private static boolean patchTileEntitySign(ClassNode type) {
        type.interfaces.add(SIGN_CACHE);
        addField(type, "nt$signCache", "Ljava/lang/Object;");
        addGetter(type, "nt$signCache", "Ljava/lang/Object;", ARETURN);
        MethodNode setter = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$setSignCache",
                "(Ljava/lang/Object;)V", null, null);
        setter.instructions.add(new VarInsnNode(ALOAD, 0));
        setter.instructions.add(new VarInsnNode(ALOAD, 1));
        setter.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "nt$signCache", "Ljava/lang/Object;"));
        setter.instructions.add(new InsnNode(RETURN));
        type.methods.add(setter);
        return true;
    }

    // ---- ResourceLocation: inject TexCache interface + ntTexEpoch, ntTexObj fields ----
    @SuppressWarnings("unchecked")
    private static boolean patchResourceLocation(ClassNode type) {
        type.interfaces.add(TEX_CACHE);
        addField(type, "ntTexEpoch", "I");
        addField(type, "ntTexObj", "Ljava/lang/Object;");

        MethodNode getEpoch = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$texEpoch", "()I", null, null);
        getEpoch.instructions.add(new VarInsnNode(ALOAD, 0));
        getEpoch.instructions.add(new FieldInsnNode(GETFIELD, type.name, "ntTexEpoch", "I"));
        getEpoch.instructions.add(new InsnNode(IRETURN));
        type.methods.add(getEpoch);

        MethodNode getObj = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$texObj",
                "()Ljava/lang/Object;", null, null);
        getObj.instructions.add(new VarInsnNode(ALOAD, 0));
        getObj.instructions.add(new FieldInsnNode(GETFIELD, type.name, "ntTexObj", "Ljava/lang/Object;"));
        getObj.instructions.add(new InsnNode(ARETURN));
        type.methods.add(getObj);

        MethodNode setTex = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, "nt$setTex",
                "(ILjava/lang/Object;)V", null, null);
        setTex.instructions.add(new VarInsnNode(ALOAD, 0));
        setTex.instructions.add(new VarInsnNode(ILOAD, 1));
        setTex.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "ntTexEpoch", "I"));
        setTex.instructions.add(new VarInsnNode(ALOAD, 0));
        setTex.instructions.add(new VarInsnNode(ALOAD, 2));
        setTex.instructions.add(new FieldInsnNode(PUTFIELD, type.name, "ntTexObj", "Ljava/lang/Object;"));
        setTex.instructions.add(new InsnNode(RETURN));
        type.methods.add(setTex);
        return true;
    }

    // ---- TextureManager: fast map lookup in bindTexture + epoch bumps on mutations ----
    private static boolean patchTextureManager(ClassNode type, boolean fastLookup, boolean trackLabelDeletes) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (fastLookup && "func_110577_a".equals(m.name) && ("(L" + RESOURCE + ";)V").equals(m.desc)) {
                for (AbstractInsnNode n : m.instructions.toArray()) {
                    if (n.getOpcode() != INVOKEINTERFACE) continue;
                    MethodInsnNode call = (MethodInsnNode) n;
                    if (!"java/util/Map".equals(call.owner) || !"get".equals(call.name)
                            || !"(Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) continue;
                    AbstractInsnNode p1 = prevInsn(n);
                    AbstractInsnNode p2 = p1 == null ? null : prevInsn(p1);
                    if (p1 instanceof VarInsnNode && p1.getOpcode() == ALOAD && ((VarInsnNode) p1).var == 1
                            && p2 instanceof FieldInsnNode && p2.getOpcode() == GETFIELD
                            && TEX_MANAGER.equals(((FieldInsnNode) p2).owner)
                            && "field_110585_a".equals(((FieldInsnNode) p2).name)) {
                        m.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TILES, "lookupTexture",
                                "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;", false));
                        changed = true;
                        break;
                    }
                }
            } else if ("func_110579_a".equals(m.name)
                    && ("(L" + RESOURCE + ";Lnet/minecraft/client/renderer/texture/ITextureObject;)Z").equals(m.desc)) {
                changed |= insertBeforeExit(m, TILES, "invalidateTextures");
            } else if ("func_147645_c".equals(m.name) && ("(L" + RESOURCE + ";)V").equals(m.desc)) {
                if (trackLabelDeletes) {
                    for (AbstractInsnNode n : m.instructions.toArray()) {
                        if (n.getOpcode() != INVOKESTATIC) continue;
                        MethodInsnNode call = (MethodInsnNode) n;
                        if ("net/minecraft/client/renderer/texture/TextureUtil".equals(call.owner)
                                && "func_147942_a".equals(call.name) && "(I)V".equals(call.desc)) {
                            InsnList hook = new InsnList();
                            hook.add(new InsnNode(DUP));
                            hook.add(new MethodInsnNode(INVOKESTATIC, LABELS, "onTextureDeleted", "(I)V", false));
                            m.instructions.insertBefore(n, hook);
                            changed = true;
                        }
                    }
                }
                changed |= insertBeforeExit(m, TILES, "invalidateTextures");
            } else if ("func_110549_a".equals(m.name)
                    && "(Lnet/minecraft/client/resources/IResourceManager;)V".equals(m.desc)) {
                changed |= insertBeforeExit(m, TILES, "onResourceReload");
            }
        }
        return changed;
    }

    // ---- RenderHelper: track standard item lighting apply/disable ----
    private static boolean patchRenderHelper(ClassNode type) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if ("func_74519_b".equals(m.name) && "()V".equals(m.desc)) {
                for (AbstractInsnNode n : m.instructions.toArray()) {
                    if (n.getOpcode() == RETURN) {
                        m.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TILES,
                                "onStandardLightingApplied", "()V", false));
                        changed = true;
                    }
                }
            } else if ("func_74518_a".equals(m.name) && "()V".equals(m.desc)) {
                m.instructions.insert(new MethodInsnNode(INVOKESTATIC, TILES,
                        "invalidateLighting", "()V", false));
                changed = true;
            }
        }
        return changed;
    }

    // ---- RenderGlobal: bump lightEpoch on block/light/world updates + EndPortal batch pass hooks ----
    private static boolean patchRenderGlobal(ClassNode type, boolean trackLight, boolean batchEndPortals) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (trackLight && (("func_72725_b".equals(m.name) && "(IIIIII)V".equals(m.desc))
                    || ("func_72732_a".equals(m.name) && ("(L" + WORLD_CLIENT + ";)V").equals(m.desc)))) {
                m.instructions.insert(new MethodInsnNode(INVOKESTATIC, TILES, "invalidateLight", "()V", false));
                changed = true;
            } else if (batchEndPortals && "func_180446_a".equals(m.name)
                    && "(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V".equals(m.desc)
                    && (m.access & ACC_STATIC) == 0) {
                MethodInsnNode profilerBlockEntities = null;
                MethodInsnNode preRenderDamaged = null;
                boolean sawBlockEntities = false;
                for (AbstractInsnNode n : m.instructions.toArray()) {
                    if (!sawBlockEntities && n instanceof LdcInsnNode
                            && "blockentities".equals(((LdcInsnNode) n).cst)) {
                        sawBlockEntities = true;
                        continue;
                    }
                    if (!(n instanceof MethodInsnNode)) continue;
                    MethodInsnNode call = (MethodInsnNode) n;
                    if (sawBlockEntities && profilerBlockEntities == null
                            && call.getOpcode() == INVOKEVIRTUAL
                            && "net/minecraft/profiler/Profiler".equals(call.owner)
                            && "func_76318_c".equals(call.name)
                            && "(Ljava/lang/String;)V".equals(call.desc)) {
                        profilerBlockEntities = call;
                    } else if (profilerBlockEntities != null && preRenderDamaged == null
                            && call.getOpcode() == INVOKESPECIAL
                            && RENDER_GLOBAL.equals(call.owner)
                            && "func_180443_s".equals(call.name)
                            && "()V".equals(call.desc)) {
                        preRenderDamaged = call;
                    }
                }
                if (profilerBlockEntities != null && preRenderDamaged != null) {
                    m.instructions.insert(profilerBlockEntities,
                            new MethodInsnNode(INVOKESTATIC, END_PORTALS, "beginPass", "()V", false));
                    m.instructions.insertBefore(preRenderDamaged,
                            new MethodInsnNode(INVOKESTATIC, END_PORTALS, "flush", "()V", false));
                    insertBeforeExit(m, END_PORTALS, "endPass");
                    changed = true;
                }
            }
        }
        return changed;
    }

    // ---- WorldClient: bump lightEpoch and chunkEpoch on client chunk load/unload ----
    private static boolean patchWorldClient(ClassNode type, boolean lightOrBox, boolean trackChunks) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if ("func_73025_a".equals(m.name) && "(IIZ)V".equals(m.desc)) {
                if (lightOrBox) changed |= insertBeforeExit(m, TILES, "invalidateLight");
                if (trackChunks) changed |= insertBeforeExit(m, SECTION_SEARCH, "chunkChanged");
            }
        }
        return changed;
    }

    // ---- ChunkProviderClient: bump chunkEpoch on loadChunk / unloadChunk ----
    private static boolean patchChunkProviderClient(ClassNode type) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (("func_73158_c".equals(m.name) && "(II)Lnet/minecraft/world/chunk/Chunk;".equals(m.desc))
                    || ("func_73234_b".equals(m.name) && "(II)V".equals(m.desc))) {
                changed |= insertBeforeExit(m, SECTION_SEARCH, "chunkChanged");
            }
        }
        return changed;
    }

    // ---- TileEntityRendererDispatcher: dedupe lighting + cache tile light + invalidate on setWorld ----
    private static boolean patchDispatcher(ClassNode type, boolean dedupeLighting,
                                           boolean cacheLight, boolean trackWorld) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if ("func_180546_a".equals(m.name) && ("(L" + TILE_ENTITY + ";FI)V").equals(m.desc)) {
                for (AbstractInsnNode n : m.instructions.toArray()) {
                    if (dedupeLighting && n.getOpcode() == INVOKESTATIC) {
                        MethodInsnNode call = (MethodInsnNode) n;
                        if (RENDER_HELPER.equals(call.owner) && "func_74519_b".equals(call.name)
                                && "()V".equals(call.desc)) {
                            call.owner = TILES;
                            call.name = "enableStandardItemLighting";
                            changed = true;
                        }
                    } else if (cacheLight && n.getOpcode() == INVOKEVIRTUAL) {
                        MethodInsnNode call = (MethodInsnNode) n;
                        if (WORLD.equals(call.owner) && "func_175626_b".equals(call.name)
                                && ("(L" + BLOCK_POS + ";I)I").equals(call.desc)) {
                            m.instructions.insertBefore(n, new VarInsnNode(ALOAD, 1));
                            m.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TILES, "tileLight",
                                    "(L" + WORLD + ";L" + BLOCK_POS + ";IL" + TILE_ENTITY + ";)I", false));
                            changed = true;
                        }
                    }
                }
            } else if (trackWorld && "func_147543_a".equals(m.name) && ("(L" + WORLD + ";)V").equals(m.desc)) {
                m.instructions.insert(new MethodInsnNode(INVOKESTATIC, TILES, "invalidateLight", "()V", false));
                changed = true;
            }
        }
        return changed;
    }

    // ---- TileEntitySignRenderer: hook text rendering loop in func_180535_a ----
    private static boolean patchSignRenderer(ClassNode type) {
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180535_a".equals(m.name) || !("(L" + TILE_SIGN + ";DDDFI)V").equals(m.desc)) continue;
            int fontSlot = -1;
            boolean hasSplit = false;
            JumpInsnNode guard = null;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if ("func_147498_b".equals(call.name) && ("()L" + FONT + ";").equals(call.desc)) {
                        AbstractInsnNode next = nextInsn(n);
                        if (next instanceof VarInsnNode && next.getOpcode() == ASTORE) {
                            fontSlot = ((VarInsnNode) next).var;
                        }
                    }
                    if ("net/minecraft/client/gui/GuiUtilRenderComponents".equals(call.owner)
                            && "func_178908_a".equals(call.name)) {
                        hasSplit = true;
                    }
                }
                if (guard == null && n.getOpcode() == ILOAD && ((VarInsnNode) n).var == 9) {
                    AbstractInsnNode next = nextInsn(n);
                    if (next != null && next.getOpcode() == IFGE) {
                        JumpInsnNode jump = (JumpInsnNode) next;
                        AbstractInsnNode t1 = nextInsn(jump.label);
                        AbstractInsnNode t2 = t1 == null ? null : nextInsn(t1);
                        if (t1 != null && t1.getOpcode() == ICONST_1
                                && t2 instanceof MethodInsnNode && t2.getOpcode() == INVOKESTATIC
                                && "net/minecraft/client/renderer/GlStateManager".equals(((MethodInsnNode) t2).owner)
                                && "func_179132_a".equals(((MethodInsnNode) t2).name)
                                && "(Z)V".equals(((MethodInsnNode) t2).desc)) {
                            guard = jump;
                        }
                    }
                }
            }
            if (!hasSplit || fontSlot < 0 || guard == null) return false;
            int colorSlot = -1;
            for (AbstractInsnNode p = prevInsn(prevInsn(guard)); p != null; p = prevInsn(p)) {
                if (p instanceof VarInsnNode && p.getOpcode() == ISTORE) {
                    colorSlot = ((VarInsnNode) p).var;
                    break;
                }
            }
            if (colorSlot < 0) return false;
            InsnList fast = new InsnList();
            fast.add(new VarInsnNode(ALOAD, 1));
            fast.add(new VarInsnNode(ALOAD, fontSlot));
            fast.add(new VarInsnNode(ILOAD, colorSlot));
            fast.add(new MethodInsnNode(INVOKESTATIC, SIGNS, "render",
                    "(L" + TILE_SIGN + ";L" + FONT + ";I)Z", false));
            fast.add(new JumpInsnNode(IFNE, guard.label));
            m.instructions.insert(guard, fast);
            return true;
        }
        return false;
    }

    // ---- TileEntitySkullRenderer: cache resolved player skull ResourceLocation ----
    private static boolean patchSkullRenderer(ClassNode type) {
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180543_a".equals(m.name)
                    || !"(FFFLnet/minecraft/util/EnumFacing;FILcom/mojang/authlib/GameProfile;I)V".equals(m.desc)) {
                continue;
            }
            int locSlot = -1;
            boolean hasSkinLookup = false;
            JumpInsnNode profileCheck = null;
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if ("net/minecraft/client/resources/DefaultPlayerSkin".equals(call.owner)
                            && "func_177335_a".equals(call.name)
                            && ("()L" + RESOURCE + ";").equals(call.desc)) {
                        AbstractInsnNode next = nextInsn(n);
                        if (next instanceof VarInsnNode && next.getOpcode() == ASTORE) {
                            locSlot = ((VarInsnNode) next).var;
                        }
                    }
                    if ("net/minecraft/client/resources/SkinManager".equals(call.owner)
                            && "func_152788_a".equals(call.name)) {
                        hasSkinLookup = true;
                    }
                }
                if (locSlot >= 0 && profileCheck == null
                        && n.getOpcode() == ALOAD && ((VarInsnNode) n).var == 7) {
                    AbstractInsnNode next = nextInsn(n);
                    if (next != null && next.getOpcode() == IFNULL) {
                        profileCheck = (JumpInsnNode) next;
                    }
                }
            }
            if (locSlot < 0 || !hasSkinLookup || profileCheck == null) return false;
            LabelNode fallback = new LabelNode();
            InsnList fast = new InsnList();
            fast.add(new VarInsnNode(ALOAD, 7));
            fast.add(new MethodInsnNode(INVOKESTATIC, SKULLS, "resolveSkullTexture",
                    "(Ljava/lang/Object;)L" + RESOURCE + ";", false));
            fast.add(new InsnNode(DUP));
            fast.add(new JumpInsnNode(IFNULL, fallback));
            fast.add(new VarInsnNode(ASTORE, locSlot));
            fast.add(new JumpInsnNode(GOTO, profileCheck.label));
            fast.add(fallback);
            fast.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{RESOURCE}));
            fast.add(new InsnNode(POP));
            m.instructions.insert(profileCheck, fast);
            return true;
        }
        return false;
    }

    // ---- TileEntityBannerRenderer: identity-keyed DESIGNS lookup + eviction hook ----
    private static boolean patchBannerRenderer(ClassNode type) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_178463_a".equals(m.name)
                    || !("(Lnet/minecraft/tileentity/TileEntityBanner;)L" + RESOURCE + ";").equals(m.desc)) {
                continue;
            }
            for (AbstractInsnNode n : m.instructions.toArray()) {
                if (n.getOpcode() != INVOKEINTERFACE) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if ("java/util/Map".equals(call.owner) && "get".equals(call.name)
                        && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
                    AbstractInsnNode p1 = prevInsn(n);
                    AbstractInsnNode p2 = p1 == null ? null : prevInsn(p1);
                    if (p1 instanceof VarInsnNode && p1.getOpcode() == ALOAD && ((VarInsnNode) p1).var == 2
                            && p2 instanceof FieldInsnNode && p2.getOpcode() == GETSTATIC
                            && TE_BANNER_RENDERER.equals(((FieldInsnNode) p2).owner)
                            && "field_178466_c".equals(((FieldInsnNode) p2).name)) {
                        m.instructions.set(n, new MethodInsnNode(INVOKESTATIC, SKULLS, "lookupBanner",
                                "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;", false));
                        changed = true;
                    }
                } else if ("java/util/Iterator".equals(call.owner) && "remove".equals(call.name)
                        && "()V".equals(call.desc)) {
                    m.instructions.insert(n, new MethodInsnNode(INVOKESTATIC, SKULLS,
                            "invalidateBanners", "()V", false));
                    changed = true;
                }
            }
        }
        return changed;
    }

    // ---- TileEntityEndPortalRenderer: batch stock EndPortals by Y layer ----
    private static boolean patchEndPortalRenderer(ClassNode type) {
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_180535_a".equals(m.name)
                    || !("(L" + TILE_END_PORTAL + ";DDDFI)V").equals(m.desc)
                    || (m.access & ACC_STATIC) != 0) {
                continue;
            }
            LabelNode original = new LabelNode();
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new VarInsnNode(ALOAD, 1));
            hook.add(new VarInsnNode(DLOAD, 2));
            hook.add(new VarInsnNode(DLOAD, 4));
            hook.add(new VarInsnNode(DLOAD, 6));
            hook.add(new VarInsnNode(ILOAD, 9));
            hook.add(new MethodInsnNode(INVOKESTATIC, END_PORTALS, "enqueue",
                    "(L" + TE_END_PORTAL_RENDERER + ";L" + TILE_END_PORTAL + ";DDDI)Z", false));
            hook.add(new JumpInsnNode(IFEQ, original));
            hook.add(new InsnNode(RETURN));
            hook.add(original);
            hook.add(new FrameNode(F_SAME, 0, null, 0, null));
            m.instructions.insert(hook);
            return true;
        }
        return false;
    }

    // ---- TileEntityItemStackRenderer: cache NBTUtil.readGameProfileFromNBT by SkullOwner NBTTagCompound identity ----
    private static boolean patchItemStackRenderer(ClassNode type) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_179022_a".equals(m.name) || !"(Lnet/minecraft/item/ItemStack;)V".equals(m.desc)) {
                continue;
            }
            changed |= redirectReadProfile(m);
        }
        return changed;
    }

    // ---- LayerCustomHead: fast-path cached ItemBlock heads + cache NBTUtil.readGameProfileFromNBT ----
    private static boolean patchLayerCustomHead(ClassNode type, boolean cacheProfile, boolean headFast) {
        boolean changed = false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (!"func_177141_a".equals(m.name)
                    || !"(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V".equals(m.desc)) {
                continue;
            }
            if (cacheProfile) {
                changed |= redirectReadProfile(m);
            }
            if (headFast) {
                LabelNode original = new LabelNode();
                InsnList hook = new InsnList();
                hook.add(new VarInsnNode(ALOAD, 0));
                hook.add(new VarInsnNode(ALOAD, 1));
                hook.add(new VarInsnNode(FLOAD, 8));
                hook.add(new MethodInsnNode(INVOKESTATIC, ITEM_MESHES, "renderCustomHead",
                        "(L" + LAYER_HEAD + ";Lnet/minecraft/entity/EntityLivingBase;F)Z", false));
                hook.add(new JumpInsnNode(IFEQ, original));
                hook.add(new InsnNode(RETURN));
                hook.add(original);
                hook.add(new FrameNode(F_SAME, 0, null, 0, null));
                m.instructions.insert(hook);
                changed = true;
            }
        }
        return changed;
    }

    private static boolean redirectReadProfile(MethodNode m) {
        boolean changed = false;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n.getOpcode() != INVOKESTATIC) continue;
            MethodInsnNode call = (MethodInsnNode) n;
            if ("net/minecraft/nbt/NBTUtil".equals(call.owner) && "func_152459_a".equals(call.name)
                    && "(Lnet/minecraft/nbt/NBTTagCompound;)Lcom/mojang/authlib/GameProfile;".equals(call.desc)) {
                call.owner = SKULLS;
                call.name = "readProfile";
                call.desc = "(Lnet/minecraft/nbt/NBTTagCompound;)Ljava/lang/Object;";
                m.instructions.insert(call, new TypeInsnNode(CHECKCAST, "com/mojang/authlib/GameProfile"));
                changed = true;
            }
        }
        return changed;
    }

    // ---- Helpers ----
    @SuppressWarnings("unchecked")
    private static void addField(ClassNode type, String name, String desc) {
        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_SYNTHETIC, name, desc, null, null));
    }

    @SuppressWarnings("unchecked")
    private static void addGetter(ClassNode type, String name, String desc, int retOp) {
        MethodNode m = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, name, "()" + desc, null, null);
        m.instructions.add(new VarInsnNode(ALOAD, 0));
        m.instructions.add(new FieldInsnNode(GETFIELD, type.name, name, desc));
        m.instructions.add(new InsnNode(retOp));
        type.methods.add(m);
    }

    private static boolean insertBeforeExit(MethodNode m, String owner, String method) {
        boolean changed = false;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            int op = n.getOpcode();
            if (op == RETURN || op == IRETURN || op == ARETURN || op == ATHROW) {
                m.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, owner, method, "()V", false));
                changed = true;
            }
        }
        return changed;
    }

    private static AbstractInsnNode nextInsn(AbstractInsnNode n) {
        do { n = n.getNext(); } while (n != null && n.getOpcode() < 0);
        return n;
    }

    private static AbstractInsnNode prevInsn(AbstractInsnNode n) {
        do { n = n.getPrevious(); } while (n != null && n.getOpcode() < 0);
        return n;
    }
}
