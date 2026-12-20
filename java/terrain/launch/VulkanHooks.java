package terrain.launch;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Route only the game's rendering entry points. LWJGL still owns the window and input. */
final class VulkanHooks implements Opcodes {
    private static final String FONT = "net/minecraft/client/gui/FontRenderer";
    private static final String MODEL = "net/minecraft/client/resources/model/IBakedModel";
    private static final String VIEW = "(L" + MODEL
            + ";Lnet/minecraft/client/renderer/block/model/ItemCameraTransforms$TransformType;)L" + MODEL + ";";
    private static final String FB = "net/minecraft/client/shader/Framebuffer";
    private static final String TARGET = "terrain/vulkan/Vulkan";
    private static final String ENTITY_LIGHT = "terrain/vulkan/EntityLight";
    private static final Set<String> CALLS = new HashSet<>(Arrays.asList(
            "glColor4f(FFFF)V", "glMatrixMode(I)V", "glEnable(I)V", "glDisable(I)V", "glDrawArrays(III)V", "glBegin(I)V", "glEnd()V", "glVertex3f(FFF)V", "glTexCoord2f(FF)V",
            "glNewList(II)V", "glEndList()V", "glCallList(I)V", "glDeleteLists(II)V",
            "glClear(I)V", "glDeleteTextures(I)V", "glCopyTexSubImage2D(IIIIIIII)V",
            "glTexImage2D(IIIIIIIILjava/nio/IntBuffer;)V", "glTexImage2D(IIIIIIIILjava/nio/ByteBuffer;)V",
            "glGetTexImage(IIIILjava/nio/IntBuffer;)V", "glTexSubImage2D(IIIIIIIILjava/nio/IntBuffer;)V", "glReadPixels(IIIIIILjava/nio/IntBuffer;)V"));

    /** The part of CALLS that only changes state. */
    private static final Set<String> STATE_CALLS = new HashSet<>(Arrays.asList(
            "glColor4f(FFFF)V", "glMatrixMode(I)V", "glEnable(I)V", "glDisable(I)V"));

    // Consecutive draws of different parts of one model typically only change
    // the model matrix. All other state can be shared until a setter runs.
    private static final Set<String> SETTERS = new HashSet<>(Arrays.asList(
            "glBlendFuncSeparateEXT", "glMultiTexCoord2fARB", "glAlphaFunc", "glBindTexture", "glBlendFunc", "glBlendFuncSeparate", "glBlendEquation",
            "glColor4f", "glColor3ub", "glColorMask", "glColorMaterial", "glCullFace",
            "glDeleteTextures", "glDepthFunc", "glDepthMask",
            "glFog", "glFogf", "glFogi", "glLight", "glLightModel", "glLineWidth", "glLogicOp",
            "glLoadIdentity", "glOrtho", "glPopMatrix", "glMultMatrix", "glRotatef",
            "glScalef", "glTranslated", "glTranslatef", "glMultiTexCoord2f", "glNormal3f", "glPolygonOffset", "glPopAttrib",
            "glScissor", "glShadeModel", "glTexEnv", "glTexEnvi", "glTexGen", "glTexGeni",
            "glTexImage2D", "glTexSubImage2D", "glTexParameterf", "glTexParameteri", "glViewport"));

    private VulkanHooks() {}

    // Only the client-side remote player gets this stamp. No changes to the
    // watcher, the local player or any of the entity flag getters themselves.
    @SuppressWarnings("unchecked")
    private static boolean stampVisuals(ClassNode type) {
        String view = "terrain/vulkan/Vulkan$VisualVersion";
        String stamp = "terrain$visualVersion";
        String callback = "func_145781_i";
        if (type.interfaces.contains(view)) return false;
        for (Object o : type.methods) {
            MethodNode m = (MethodNode) o;
            if (callback.equals(m.name) || stamp.equals(m.name)) return false;
        }
        type.interfaces.add(view);
        type.fields.add(new FieldNode(ACC_PRIVATE | ACC_VOLATILE | ACC_SYNTHETIC, stamp, "I", null, null));
        MethodNode read = new MethodNode(ACC_PUBLIC | ACC_SYNTHETIC, stamp, "()I", null, null);
        read.instructions.add(new VarInsnNode(ALOAD, 0));
        read.instructions.add(new FieldInsnNode(GETFIELD, type.name, stamp, "I"));
        read.instructions.add(new InsnNode(IRETURN));
        type.methods.add(read);

        MethodNode update = new MethodNode(ACC_PUBLIC, callback, "(I)V", null, null);
        InsnList code = update.instructions;
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new InsnNode(DUP));
        code.add(new FieldInsnNode(GETFIELD, type.name, stamp, "I"));
        code.add(new InsnNode(ICONST_1));
        code.add(new InsnNode(IADD));
        code.add(new FieldInsnNode(PUTFIELD, type.name, stamp, "I"));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ILOAD, 1));
        code.add(new MethodInsnNode(INVOKESPECIAL, type.superName, callback, "(I)V", false));
        code.add(new InsnNode(RETURN));
        type.methods.add(update);
        return true;
    }

    private static boolean filterPair(MethodNode m) {
        MethodInsnNode first = null;
        int loads = 0;
        for (AbstractInsnNode n : m.instructions.toArray()) {
            int op = n.getOpcode();
            if (op == INVOKESTATIC) {
                MethodInsnNode call = (MethodInsnNode) n;
                if ("org/lwjgl/opengl/GL11".equals(call.owner) && "glTexParameteri".equals(call.name)
                        && "(III)V".equals(call.desc)) {
                    if (first != null && loads == 3) {
                        m.instructions.remove(first);
                        m.instructions.set(call, new MethodInsnNode(INVOKESTATIC, TARGET,
                                "setFilters", "(IIIIII)V", false));
                        return true;
                    }
                    first = call;
                    loads = 0;
                    continue;
                }
            }
            if (op == SIPUSH || op == ILOAD) ++loads;
            else if (op != -1 || n instanceof FrameNode) first = null;
        }
        return false;
    }

    static boolean patch(ClassNode type) {
        for (Object obj : type.methods) {
            MethodNode method = (MethodNode) obj;
            for (AbstractInsnNode n = method.instructions.getFirst(); n != null; n = n.getNext()) {
                if (n instanceof MethodInsnNode && (TARGET.equals(((MethodInsnNode) n).owner)
                        || ENTITY_LIGHT.equals(((MethodInsnNode) n).owner))) return false;
            }
        }
        boolean vertices = !Boolean.getBoolean("nativeterrain.noVertices");
        if (vertices && VertexHooks.WRITER.equals(type.name)) return VertexHooks.patchWriter(type);
        boolean flags = !Boolean.getBoolean("nativeterrain.noPlayerFlags");
        if (flags && "net/minecraft/client/entity/EntityOtherPlayerMP".equals(type.name))
            return stampVisuals(type);
        boolean visuals = flags && (type.name.startsWith("net/minecraft/client/renderer/entity/")
                || type.name.startsWith("net/minecraft/client/model/"));
        boolean changed = false;
        boolean minecraft = "net/minecraft/client/Minecraft".equals(type.name);
        boolean armor = "net/minecraft/client/renderer/entity/layers/LayerArmorBase".equals(type.name);
        boolean armorCache = !Boolean.getBoolean("nativeterrain.noArmorCache");
        boolean biped = armorCache && "net/minecraft/client/model/ModelBiped".equals(type.name);
        boolean living = "net/minecraft/client/renderer/entity/RendererLivingEntity".equals(type.name);
        boolean simpleTint = living && constantTint(type);
        boolean playerLight = "net/minecraft/client/renderer/entity/RenderManager".equals(type.name)
                && !Boolean.getBoolean("nativeterrain.noPlayerLight");
        for (Object obj : type.methods) {
            MethodNode method = (MethodNode) obj;
            if ("net/minecraft/client/settings/GameSettings".equals(type.name)
                    && "setOptionFloatValueOF".equals(method.name)
                    && "(Lnet/minecraft/client/settings/GameSettings$Options;F)V".equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                // M5 can otherwise switch to its multi-texture renderer
                // during a live Vulkan session, including in a loaded world.
                LabelNode original = new LabelNode();
                InsnList guard = new InsnList();
                guard.add(new VarInsnNode(ALOAD, 1));
                guard.add(new VarInsnNode(FLOAD, 2));
                guard.add(new MethodInsnNode(INVOKESTATIC, TARGET, "requiresOpenGL",
                        "(Ljava/lang/Enum;F)Z", false));
                guard.add(new JumpInsnNode(IFEQ, original));
                guard.add(new InsnNode(RETURN));
                guard.add(original);
                guard.add(new FrameNode(F_SAME, 0, null, 0, null));
                method.instructions.insert(guard);
                changed = true;
            }
            if ("net/minecraftforge/client/ForgeHooksClient".equals(type.name)
                    && "handleCameraTransforms".equals(method.name) && VIEW.equals(method.desc)
                    && (method.access & ACC_STATIC) != 0) {
                itemView(method);
                changed = true;
            }
            if (vertices) changed |= VertexHooks.fuse(type.name, method);
            if ("net/minecraft/client/renderer/texture/AbstractTexture".equals(type.name) &&
                    "func_174937_a".equals(method.name) && "(ZZ)V".equals(method.desc) &&
                    !Boolean.getBoolean("nativeterrain.noFilters")) changed |= filterPair(method);
            if ("net/minecraft/client/renderer/WorldVertexBufferUploader".equals(type.name) &&
                    "func_181679_a".equals(method.name) && ("(L" + VertexHooks.WRITER + ";)V").equals(method.desc)
                    && !Boolean.getBoolean("nativeterrain.noUpload")) {
                LabelNode normal = new LabelNode();
                InsnList body = new InsnList();
                body.add(new VarInsnNode(ALOAD, 1));
                body.add(new MethodInsnNode(INVOKESTATIC, TARGET, "uploadDraw",
                        "(L" + VertexHooks.WRITER + ";)Z", false));
                body.add(new JumpInsnNode(IFEQ, normal));
                body.add(new InsnNode(RETURN));
                body.add(normal);
                body.add(new FrameNode(F_SAME, 0, null, 0, null));
                method.instructions.insert(body);
                changed = true;
            }
            if (armor && armorCache && "func_177141_a".equals(method.name)
                    && "(Lnet/minecraft/entity/EntityLivingBase;FFFFFFF)V".equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                armorLayer(method);
                changed = true;
            }
            if (armor && armorCache && "getArmorResource".equals(method.name)
                    && "(Lnet/minecraft/entity/Entity;Lnet/minecraft/item/ItemStack;ILjava/lang/String;)Lnet/minecraft/util/ResourceLocation;".equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                armorResource(method);
                changed = true;
            }
            if (biped && "func_78087_a".equals(method.name)
                    && "(FFFFFFLnet/minecraft/entity/Entity;)V".equals(method.desc)
                    && (method.access & ACC_STATIC) == 0) {
                bipedAngles(method);
                changed = true;
            }
            if (living && "func_177067_a".equals(method.name)) changed |= displayName(method);
            if (minecraft && "func_71411_J".equals(method.name) && "()V".equals(method.desc)) {
                method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "start", "()V", false));
                changed = true;
            }
            if (type.name.equals("net/minecraft/client/model/ModelRenderer")
                    && method.name.equals("func_78785_a") && method.desc.equals("(F)V")) {
                modelPart(type, method);
                changed = true;
            }
            if (type.name.equals("net/minecraft/client/renderer/entity/RenderItem")
                    && method.name.equals("func_175045_a")
                    && method.desc.equals("(Lnet/minecraft/client/resources/model/IBakedModel;ILnet/minecraft/item/ItemStack;)V")) {
                itemMesh(method);
                changed = true;
            }
            if (type.name.equals("net/minecraft/client/renderer/BlockModelRenderer")
                    && method.name.equals("func_178262_a") && method.desc.equals("(L" + MODEL + ";FFFF)V")
                    && !Boolean.getBoolean("nativeterrain.noModelMeshes")) {
                modelMesh(method);
                changed = true;
            }
            if ("net/minecraft/client/renderer/entity/Render".equals(type.name)
                    && "func_147906_a".equals(method.name)
                    && "(Lnet/minecraft/entity/Entity;Ljava/lang/String;DDDI)V".equals(method.desc))
                changed |= nameplate(method);
            boolean sky = "net/minecraft/client/renderer/RenderGlobal".equals(type.name)
                    && "func_174976_a".equals(method.name) && "(FI)V".equals(method.desc);
            if (sky) {
                method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "beginSky", "()V", false));
                changed = true;
            }
            boolean text = type.name.equals("net/minecraft/client/gui/FontRenderer")
                    && "func_78255_a".equals(method.name) && "(Ljava/lang/String;Z)V".equals(method.desc);
            if (text) {
                method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "beginText", "()V", false));
                changed = true;
            }
            boolean helper = type.name.equals("net/minecraft/client/renderer/OpenGlHelper");
            if (helper && "func_176071_a".equals(method.name) && "(ILjava/nio/ByteBuffer;I)V".equals(method.desc)) {
                method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "vboChanged", "()V", false));
                changed = true;
            } else if (helper && "func_176074_g".equals(method.name) && "(I)V".equals(method.desc)) {
                method.instructions.insert(new MethodInsnNode(INVOKESTATIC, TARGET, "vboDeleted", "(I)V", false));
                method.instructions.insert(new VarInsnNode(ILOAD, 0));
                changed = true;
            }
            boolean fbo = helper
                    && "func_148822_b".equals(method.name) && "()Z".equals(method.desc);
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (armor && n.getOpcode() == ANEWARRAY && "java/lang/Object".equals(((TypeInsnNode) n).desc)
                        && n.getPrevious() != null && n.getPrevious().getPrevious() instanceof LdcInsnNode) {
                    int size = n.getPrevious().getOpcode() - ICONST_0;
                    Object pattern = ((LdcInsnNode) n.getPrevious().getPrevious()).cst;
                    if (size == 1 && "_%s".equals(pattern)
                            || size == 3 && "textures/models/armor/%s_layer_%d%s.png".equals(pattern)
                            || size == 4 && "%s:textures/models/armor/%s_layer_%d%s.png".equals(pattern)) {
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "armorArgs",
                                "(I)[Ljava/lang/Object;", false));
                        changed = true;
                        continue;
                    }
                }
                if (sky && (n.getOpcode() == RETURN || n.getOpcode() == ATHROW))
                    method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, "endSky", "()V", false));
                if (text && (n.getOpcode() == RETURN || n.getOpcode() == ATHROW))
                    method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, "endText", "()V", false));
                if (fbo && n.getOpcode() == IRETURN) {
                    method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET,
                            "framebuffers", "(Z)Z", false));
                    changed = true;
                }
                if (helper && n.getOpcode() == RETURN && "(I)V".equals(method.desc)
                        && ("func_153161_d".equals(method.name) || "func_153187_e".equals(method.name))) {
                    method.instructions.insertBefore(n, new VarInsnNode(ILOAD, 0));
                    method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET,
                            "func_153161_d".equals(method.name) ? "useProgram" : "deleteProgram", "(I)V", false));
                    changed = true;
                }
                if (FB.equals(type.name) && n.getOpcode() == RETURN) {
                    if ("func_147610_a".equals(method.name) && "(Z)V".equals(method.desc)) {
                        method.instructions.insertBefore(n, new VarInsnNode(ALOAD, 0));
                        method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET,
                                "bindFramebuffer", "(L" + FB + ";)V", false));
                        changed = true;
                    } else if ("func_147609_e".equals(method.name) && "()V".equals(method.desc)) {
                        method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET,
                                "unbindFramebuffer", "()V", false));
                        changed = true;
                    }
                }
                if (minecraft && n.getOpcode() == INVOKEVIRTUAL) {
                    MethodInsnNode blit = (MethodInsnNode) n;
                    if (FB.equals(blit.owner) && "func_147615_c".equals(blit.name) && "(II)V".equals(blit.desc)) {
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "screen",
                                "(L" + FB + ";II)V", false));
                        changed = true;
                    }
                }
                if (armor && armorCache && "func_177182_a".equals(method.name) && n.getOpcode() == INVOKEVIRTUAL) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if ("net/minecraft/item/ItemArmor".equals(call.owner) && "func_82814_b".equals(call.name)
                            && "(Lnet/minecraft/item/ItemStack;)I".equals(call.desc)) {
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "armorColor",
                                "(Lnet/minecraft/item/ItemArmor;Lnet/minecraft/item/ItemStack;)I", false));
                        changed = true;
                        continue;
                    }
                }
                if (playerLight && n.getOpcode() == INVOKEVIRTUAL) {
                    MethodInsnNode call = (MethodInsnNode) n;
                    if ("net/minecraft/entity/Entity".equals(call.owner) && "func_70070_b".equals(call.name)
                            && "(F)I".equals(call.desc)) {
                        // EntityLight.eye serves stock entities and hands players to Vulkan.playerLight.
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, ENTITY_LIGHT, "eye",
                                "(Lnet/minecraft/entity/Entity;F)I", false));
                        changed = true;
                        continue;
                    }
                }
                if (visuals && n.getOpcode() == INVOKEVIRTUAL) {
                    MethodInsnNode flag = (MethodInsnNode) n;
                    if ("func_70093_af".equals(flag.name) && "()Z".equals(flag.desc)
                            && (flag.owner.startsWith("net/minecraft/entity/")
                            || flag.owner.startsWith("net/minecraft/client/entity/"))) {
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "crouched",
                                "(Lnet/minecraft/entity/Entity;)Z", false));
                        changed = true;
                        continue;
                    }
                    if ("func_175148_a".equals(flag.name)
                            && "(Lnet/minecraft/entity/player/EnumPlayerModelParts;)Z".equals(flag.desc)
                            && ("net/minecraft/client/entity/AbstractClientPlayer".equals(flag.owner)
                            || "net/minecraft/entity/player/EntityPlayer".equals(flag.owner))) {
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "visiblePart",
                                "(Lnet/minecraft/entity/player/EntityPlayer;" + flag.desc.substring(1), false));
                        changed = true;
                        continue;
                    }
                }
                if (living && "func_77043_a".equals(method.name) && n.getOpcode() == INVOKESTATIC) {
                    MethodInsnNode strip = (MethodInsnNode) n;
                    if ("net/minecraft/util/EnumChatFormatting".equals(strip.owner)
                            && "func_110646_a".equals(strip.name)
                            && "(Ljava/lang/String;)Ljava/lang/String;".equals(strip.desc)) {
                        strip.owner = TARGET;
                        strip.name = "plainName";
                        changed = true;
                        continue;
                    }
                }
                if (simpleTint && method.name.equals("func_177092_a") && n.getOpcode() == INVOKEVIRTUAL) {
                    MethodInsnNode light = (MethodInsnNode) n;
                    if ("net/minecraft/entity/EntityLivingBase".equals(light.owner)
                            && "func_70013_c".equals(light.name) && "(F)F".equals(light.desc)) {
                        method.instructions.insertBefore(n, new VarInsnNode(ALOAD, 0));
                        // EntityLight.tint serves stock renderers and hands the rest to Vulkan.tintBrightness.
                        method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, ENTITY_LIGHT, "tint",
                                "(Lnet/minecraft/entity/EntityLivingBase;FL" + type.name + ";)F", false));
                        changed = true;
                        continue;
                    }
                }
                if (n.getOpcode() == INVOKEVIRTUAL && method.name.equals("func_147906_a")
                        && type.name.equals("net/minecraft/client/renderer/entity/Render")) {
                    MethodInsnNode font = (MethodInsnNode) n;
                    if (FONT.equals(font.owner)) {
                        boolean width = font.name.equals("func_78256_a") && font.desc.equals("(Ljava/lang/String;)I");
                        boolean draw = font.name.equals("func_78276_b") && font.desc.equals("(Ljava/lang/String;III)I");
                        if (width || draw) {
                            method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET,
                                    width ? "labelWidth" : "drawLabel", "(L" + FONT + ";" + font.desc.substring(1), false));
                            changed = true;
                            continue;
                        }
                    }
                }
                if (n.getOpcode() != INVOKESTATIC) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                // OptiFine region VBOs carry region-relative coordinates. Keep
                // section-relative inputs for Vulkan without editing optionsof.txt.
                if ("Config".equals(call.owner) && "isRenderRegions".equals(call.name)
                        && "()Z".equals(call.desc) && OptiFineSupport.requested()) {
                    method.instructions.insert(call, new MethodInsnNode(INVOKESTATIC, TARGET,
                            "renderRegions", "(Z)Z", false));
                    changed = true;
                    continue;
                }
                if (armor && "java/lang/String".equals(call.owner) && "format".equals(call.name)
                        && "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;".equals(call.desc)) {
                    call.owner = TARGET;
                    call.name = "armorName";
                    changed = true;
                    continue;
                }
                if (route(method, call, true)) {
                    changed = true;
                } else if (minecraft && "org/lwjgl/opengl/Display".equals(call.owner)
                        && "()V".equals(call.desc) && ("update".equals(call.name) || "destroy".equals(call.name))) {
                    call.owner = TARGET;
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * Route one OpenGL call: the text flush and dirty flag a state change
     * needs, and the entry points here that track state themselves. With
     * draws, also the calls that submit geometry, pixels or texture data.
     * Classes outside the game and Forge take only the state part.
     */
    static boolean route(MethodNode method, MethodInsnNode call, boolean draws) {
        boolean changed = false;
        if (("glActiveTexture".equals(call.name) || "glActiveTextureARB".equals(call.name))
                && "(I)V".equals(call.desc) && call.owner.startsWith("org/lwjgl/opengl/")) {
            method.instructions.insertBefore(call, new InsnNode(DUP));
            method.instructions.insert(call, new MethodInsnNode(INVOKESTATIC, TARGET,
                    "activeTexture", "(I)V", false));
            changed = true;
        }
        if (call.owner.startsWith("org/lwjgl/opengl/") &&
                ("glBindTexture".equals(call.name) && "(II)V".equals(call.desc)
                || "glColor4f".equals(call.name) && "(FFFF)V".equals(call.desc)
                || ("glMultiTexCoord2f".equals(call.name) || "glMultiTexCoord2fARB".equals(call.name))
                && "(IFF)V".equals(call.desc))) {
            if ("glBindTexture".equals(call.name))
                method.instructions.insertBefore(call, new MethodInsnNode(INVOKESTATIC, TARGET,
                        "flushText", "()V", false));
            call.owner = TARGET;
            return true;
        }
        if (call.owner.startsWith("org/lwjgl/opengl/") && SETTERS.contains(call.name)) {
            // Unicode glyphs and formatting can change the atlas.
            if ("glColor3ub".equals(call.name))
                method.instructions.insertBefore(call, new MethodInsnNode(INVOKESTATIC, TARGET,
                        "flushText", "()V", false));
            String signal;
            switch (call.name) {
                case "glLoadIdentity": case "glOrtho": case "glPopMatrix": case "glMultMatrix":
                case "glRotatef": case "glScalef": case "glTranslated": case "glTranslatef":
                    signal = "matrixChanged"; break;
                case "glColor4f": case "glColor3ub": signal = "colorChanged"; break;
                case "glMultiTexCoord2f": case "glMultiTexCoord2fARB": signal = "lightChanged"; break;
                case "glNormal3f": signal = "normalChanged"; break;
                case "glCullFace": signal = "cullChanged"; break;
                case "glLight": case "glLightModel": signal = "lightingChanged"; break;
                case "glAlphaFunc": signal = "alphaChanged"; break;
                case "glDepthFunc": case "glDepthMask": signal = "depthChanged"; break;
                case "glBlendFunc": case "glBlendFuncSeparate": case "glBlendFuncSeparateEXT":
                    signal = "blendChanged"; break;
                case "glTexParameterf": case "glTexParameteri": signal = "samplerChanged"; break;
                case "glBindTexture": case "glTexEnv": case "glTexEnvi": signal = "textureChanged"; break;
                default: signal = "changed";
            }
            method.instructions.insert(call, new MethodInsnNode(INVOKESTATIC, TARGET, signal, "()V", false));
            changed = true;
        }
        if ("org/lwjgl/opengl/GL11".equals(call.owner)
                && (draws ? CALLS : STATE_CALLS).contains(call.name + call.desc)) {
            call.owner = TARGET;
            changed = true;
        }
        return changed;
    }

    // Replace only the adjacent name-to-text conversion in the label renderer.
    private static boolean displayName(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray()) {
            if (n.getOpcode() != INVOKEVIRTUAL || n.getNext() == null
                    || n.getNext().getOpcode() != INVOKEINTERFACE) continue;
            MethodInsnNode entity = (MethodInsnNode) n, component = (MethodInsnNode) n.getNext();
            if ("net/minecraft/entity/EntityLivingBase".equals(entity.owner) && "func_145748_c_".equals(entity.name)
                    && "()Lnet/minecraft/util/IChatComponent;".equals(entity.desc)
                    && "net/minecraft/util/IChatComponent".equals(component.owner)
                    && "func_150254_d".equals(component.name) && "()Ljava/lang/String;".equals(component.desc)) {
                method.instructions.remove(component);
                method.instructions.set(n, new MethodInsnNode(INVOKESTATIC, TARGET, "formattedName",
                        "(Lnet/minecraft/entity/EntityLivingBase;)Ljava/lang/String;", false));
                return true;
            }
        }
        return false;
    }

    // Only shortcut the stock nameplate rectangle and its two text passes.
    // Keep distance checks, event hooks, transforms and state cleanup in Forge.
    private static boolean nameplate(MethodNode method) {
        AbstractInsnNode begin = null, restore = null;
        int strings = 0, corners = 0;
        boolean halfWidth = false, offset = false, font = false;
        for (AbstractInsnNode node : method.instructions.toArray()) {
            if (node instanceof VarInsnNode) {
                int slot = ((VarInsnNode) node).var;
                if (node.getOpcode() == ISTORE) {
                    halfWidth |= slot == 18;
                    offset |= slot == 17;
                }
                if (node.getOpcode() == ASTORE && slot == 12) font = true;
            }
            if (begin != null && (node instanceof FrameNode || node instanceof JumpInsnNode)) return false;
            if (!(node instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode) node;
            if ("net/minecraft/client/renderer/GlStateManager".equals(call.owner)) {
                if ("func_179090_x".equals(call.name) && halfWidth && font && offset) begin = node;
                if ("func_179145_e".equals(call.name) && begin != null) {
                    restore = node;
                    break;
                }
            }
            if (begin == null) continue;
            if (FONT.equals(call.owner) && "func_78276_b".equals(call.name)) ++strings;
            if ("func_181675_d".equals(call.name)) ++corners;
        }
        if (restore == null || strings != 2 || corners != 4) return false;
        LabelNode done = new LabelNode();
        InsnList fast = new InsnList();
        fast.add(new VarInsnNode(ALOAD, 12));
        fast.add(new VarInsnNode(ALOAD, 2));
        fast.add(new VarInsnNode(ILOAD, 18));
        fast.add(new VarInsnNode(ILOAD, 17));
        fast.add(new MethodInsnNode(INVOKESTATIC, TARGET, "nameplate", "(L" + FONT + ";Ljava/lang/String;II)Z", false));
        fast.add(new JumpInsnNode(IFNE, done));
        method.instructions.insert(begin, fast);
        InsnList tail = new InsnList();
        tail.add(done);
        tail.add(new FrameNode(F_SAME, 0, null, 0, null));
        tail.add(new MethodInsnNode(INVOKESTATIC, TARGET, "endNameplate", "()V", false));
        method.instructions.insertBefore(restore, tail);
        return true;
    }

    private static boolean constantTint(ClassNode type) {
        for (Object o : type.methods) {
            MethodNode method = (MethodNode) o;
            if (!"func_77030_a".equals(method.name)
                    || !"(Lnet/minecraft/entity/EntityLivingBase;FF)I".equals(method.desc)) continue;
            int seen = 0;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() == -1) continue;
                if (n.getOpcode() != (seen++ == 0 ? ICONST_0 : IRETURN)) return false;
            }
            return seen == 2;
        }
        return false;
    }

    private static void modelPart(ClassNode type, MethodNode method) {
        InsnList hook = new InsnList();
        LabelNode original = new LabelNode();
        AbstractInsnNode reset = null;
        if (OptiFineSupport.installed()) {
            // M5 checks the display-list generation on every visible part.
            // Hook just after that check. Its normal render method still
            // handles custom materials, animation callbacks and scaling.
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (n.getOpcode() == INVOKESPECIAL
                        && "checkResetDisplayList".equals(((MethodInsnNode) n).name)) {
                    reset = n;
                    break;
                }
            }
            if (reset == null) return;
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new FieldInsnNode(GETFIELD, type.name, "textureLocation", "Lnet/minecraft/util/ResourceLocation;"));
            hook.add(new JumpInsnNode(IFNONNULL, original));
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new FieldInsnNode(GETFIELD, type.name, "modelUpdater", "Lnet/optifine/entity/model/anim/ModelUpdater;"));
            hook.add(new JumpInsnNode(IFNONNULL, original));
            for (String axis : new String[]{"scaleX", "scaleY", "scaleZ"}) {
                hook.add(new VarInsnNode(ALOAD, 0));
                hook.add(new FieldInsnNode(GETFIELD, type.name, axis, "F"));
                hook.add(new InsnNode(FCONST_1));
                hook.add(new InsnNode(FCMPL));
                hook.add(new JumpInsnNode(IFNE, original));
            }
        }
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new FieldInsnNode(GETFIELD, type.name, "field_78812_q", "Z"));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new FieldInsnNode(GETFIELD, type.name, "field_78811_r", "I"));
        hook.add(new VarInsnNode(FLOAD, 1));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "modelPart",
                "(L" + type.name + ";IF)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(RETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        if (reset == null) method.instructions.insert(hook);
        else method.instructions.insert(reset, hook);
    }

    private static void itemView(MethodNode method) {
        InsnList code = new InsnList();
        LabelNode original = new LabelNode();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ALOAD, 1));
        code.add(new MethodInsnNode(INVOKESTATIC, TARGET, "itemView", VIEW, false));
        code.add(new InsnNode(DUP));
        code.add(new JumpInsnNode(IFNULL, original));
        code.add(new InsnNode(ARETURN));
        code.add(original);
        code.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{MODEL}));
        code.add(new InsnNode(POP));
        method.instructions.insert(code);
    }

    // Only the stock two-query body is replaced. A negative result selects it.
    static boolean worldLight(ClassNode type) {
        if (!"net/minecraft/world/World".equals(type.name)) return false;
        String pos = "Lnet/minecraft/util/BlockPos;", query = "(Lnet/minecraft/world/EnumSkyBlock;" + pos + ")I";
        for (Object raw : type.methods) {
            MethodNode method = (MethodNode) raw;
            if (!"func_175626_b".equals(method.name) || !("(" + pos + "I)I").equals(method.desc)
                    || (method.access & ACC_STATIC) != 0) continue;
            int queries = 0;
            for (AbstractInsnNode n : method.instructions.toArray()) {
                if (!(n instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) n;
                if (call.getOpcode() != INVOKEVIRTUAL || !type.name.equals(call.owner)
                        || !"func_175705_a".equals(call.name) || !query.equals(call.desc)) return false;
                queries++;
            }
            if (queries != 2) return false;
            InsnList hook = new InsnList();
            LabelNode original = new LabelNode();
            hook.add(new VarInsnNode(ALOAD, 0));
            hook.add(new VarInsnNode(ALOAD, 1));
            hook.add(new VarInsnNode(ILOAD, 2));
            hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "combinedLight",
                    "(Lnet/minecraft/world/World;" + pos + "I)I", false));
            hook.add(new InsnNode(DUP));
            hook.add(new JumpInsnNode(IFLT, original));
            hook.add(new InsnNode(IRETURN));
            hook.add(original);
            hook.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{INTEGER}));
            hook.add(new InsnNode(POP));
            method.instructions.insert(hook);
            return true;
        }
        return false;
    }

    private static void modelMesh(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray())
            if (n.getOpcode() == RETURN || n.getOpcode() == ATHROW)
                method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, "endModel", "()V", false));
        InsnList hook = new InsnList();
        LabelNode original = new LabelNode();
        hook.add(new VarInsnNode(ALOAD, 1));
        for (int i = 2; i <= 5; i++) hook.add(new VarInsnNode(FLOAD, i));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "beginModel", "(L" + MODEL + ";FFFF)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(RETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        method.instructions.insert(hook);
    }

    private static void itemMesh(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray())
            if (n.getOpcode() == RETURN || n.getOpcode() == ATHROW)
                method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, "endItem", "()V", false));
        InsnList hook = new InsnList();
        LabelNode original = new LabelNode();
        hook.add(new VarInsnNode(ALOAD, 1));
        hook.add(new VarInsnNode(ILOAD, 2));
        hook.add(new VarInsnNode(ALOAD, 3));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "beginItem",
                "(Lnet/minecraft/client/resources/model/IBakedModel;ILnet/minecraft/item/ItemStack;)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(RETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        method.instructions.insert(hook);
    }

    private static void armorLayer(MethodNode method) {
        for (AbstractInsnNode n : method.instructions.toArray())
            if (n.getOpcode() == RETURN || n.getOpcode() == ATHROW)
                method.instructions.insertBefore(n, new MethodInsnNode(INVOKESTATIC, TARGET, "endArmorLayer", "()V", false));
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 1));
        hook.add(new VarInsnNode(FLOAD, 2));
        hook.add(new VarInsnNode(FLOAD, 3));
        hook.add(new VarInsnNode(FLOAD, 5));
        hook.add(new VarInsnNode(FLOAD, 6));
        hook.add(new VarInsnNode(FLOAD, 7));
        hook.add(new VarInsnNode(FLOAD, 8));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "beginArmorLayer",
                "(Lnet/minecraft/client/renderer/entity/layers/LayerArmorBase;Lnet/minecraft/entity/Entity;FFFFFF)V",
                false));
        method.instructions.insert(hook);
    }

    private static void armorResource(MethodNode method) {
        LabelNode original = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 1));
        hook.add(new VarInsnNode(ALOAD, 2));
        hook.add(new VarInsnNode(ILOAD, 3));
        hook.add(new VarInsnNode(ALOAD, 4));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "armorResource",
                "(Lnet/minecraft/client/renderer/entity/layers/LayerArmorBase;Lnet/minecraft/entity/Entity;Lnet/minecraft/item/ItemStack;ILjava/lang/String;)Lnet/minecraft/util/ResourceLocation;",
                false));
        hook.add(new InsnNode(DUP));
        hook.add(new JumpInsnNode(IFNULL, original));
        hook.add(new InsnNode(ARETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME1, 0, null, 1, new Object[]{"net/minecraft/util/ResourceLocation"}));
        hook.add(new InsnNode(POP));
        method.instructions.insert(hook);
    }

    private static void bipedAngles(MethodNode method) {
        LabelNode original = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(FLOAD, 1));
        hook.add(new VarInsnNode(FLOAD, 2));
        hook.add(new VarInsnNode(FLOAD, 3));
        hook.add(new VarInsnNode(FLOAD, 4));
        hook.add(new VarInsnNode(FLOAD, 5));
        hook.add(new VarInsnNode(FLOAD, 6));
        hook.add(new VarInsnNode(ALOAD, 7));
        hook.add(new MethodInsnNode(INVOKESTATIC, TARGET, "skipArmorAngles",
                "(Lnet/minecraft/client/model/ModelBiped;FFFFFFLnet/minecraft/entity/Entity;)Z", false));
        hook.add(new JumpInsnNode(IFEQ, original));
        hook.add(new InsnNode(RETURN));
        hook.add(original);
        hook.add(new FrameNode(F_SAME, 0, null, 0, null));
        method.instructions.insert(hook);
    }
}
