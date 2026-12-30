package com.gtnewhorizons.horizonqa.examples.tests;

import java.awt.Point;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.MovingObjectPosition.MovingObjectType;
import net.minecraft.world.WorldSettings.GameType;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.api.client.ClientTarget;
import com.gtnewhorizons.horizonqa.api.client.ClientTest;
import com.gtnewhorizons.horizonqa.examples.ExamplesMod;

@GameTestHolder(value = ExamplesMod.MODID, clientOnly = true)
public final class ClientInputTests {

    private ClientInputTests() {}

    @GameTest(timeoutTicks = 200)
    public static void probeStaysOpenAcrossServerTicks(GameTestHelper helper) {
        long[] openedAt = new long[1];
        ClientTest.scenario(helper)
            .client(
                "open input probe",
                c -> Minecraft.getMinecraft()
                    .displayGuiScreen(new Probe()))
            .awaitScreen(Probe.class)
            .server(
                "record the server tick",
                () -> openedAt[0] = helper.getWorld()
                    .getTotalWorldTime())
            .step("keep the probe open for five server ticks")
            .waitTicks(5)
            .server(
                "check elapsed ticks",
                () -> helper.assertEquals(
                    5L,
                    helper.getWorld()
                        .getTotalWorldTime() - openedAt[0]))
            .client("check the probe", c -> c.screen(Probe.class))
            .succeed();
    }

    @GameTest(timeoutTicks = 400)
    public static void eventsMatchPolledState(GameTestHelper helper) {
        ClientTarget handle = ClientTarget
            .point("drag handle", w -> new Point(20, 20), w -> w.screen() instanceof Probe);
        ClientTest.scenario(helper)
            .resizeWindow(800, 600)
            .client(
                "open input probe",
                c -> Minecraft.getMinecraft()
                    .displayGuiScreen(new Probe()))
            .key(Keyboard.KEY_A, 'a')
            .scroll(handle, -37)
            .click(handle)
            .client(
                "click reached the handle",
                c -> { if (!c.screen(Probe.class).clicked) throw new AssertionError("Missing click at the handle"); })
            .drag(handle)
            .to(60, 40)
            .overFrames(3)
            .client("check dispatch and release", c -> {
                Probe probe = c.screen(Probe.class);
                if (!probe.typed || !probe.scrolled || !probe.dragged) {
                    throw new AssertionError(
                        "typed=" + probe.typed + ", scrolled=" + probe.scrolled + ", dragged=" + probe.dragged);
                }
                if (Keyboard.isKeyDown(Keyboard.KEY_A) || Mouse.isButtonDown(0) || Mouse.getDWheel() != 0) {
                    throw new AssertionError("Input remained held after dispatch");
                }
            })
            .succeed();
    }

    /** Walks toward a labeled dirt block and mines it through normal survival input. */
    @GameTest(template = "mining_lane", timeoutTicks = 400)
    public static void walkAndMineDirt(GameTestHelper helper) {
        EntityPlayerMP player = (EntityPlayerMP) helper.getWorld().playerEntities.get(0);
        restorePlayerAfterTest(helper, player);
        TestPos start = helper.absolute("start");
        TestPos target = helper.absolute("target");
        KeyBinding[] attack = new KeyBinding[1];
        player.setGameType(GameType.SURVIVAL);
        player.playerNetServerHandler.setPlayerLocation(start.x() + 0.5, start.y(), start.z() + 0.5, 90, 0);
        ClientTest.scenario(helper)
            .awaitClient("standing in the lane in survival", c -> {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc.playerController.isInCreativeMode() || !mc.thePlayer.onGround
                    || mc.thePlayer.getDistanceSq(start.x() + 0.5, start.y() + mc.thePlayer.yOffset, start.z() + 0.5)
                        > 0.01)
                    throw new AssertionError("Waiting for survival mode and the starting position");
            })
            .lookAt(helper.pos("target"))
            .hold(settings -> settings.keyBindForward, 10)
            .awaitServer("walked toward the dirt", () -> {
                helper.assertTrue(player.posZ >= start.z() + 1.5, "Player z=" + player.posZ);
                helper.assertTrue(Math.abs(player.rotationYaw) < 0.1, "Server yaw=" + player.rotationYaw);
                helper.recordDiagnostic(
                    "Walked from z=" + (start.z() + 0.5)
                        + " to "
                        + player.posZ
                        + ", yaw="
                        + player.rotationYaw
                        + ", pitch="
                        + player.rotationPitch);
                helper.assertBlockPresent(Blocks.dirt, "target");
            })
            .lookAt(helper.pos("target"))
            .awaitClient("crosshair on dirt without grabbing the cursor", c -> {
                Minecraft mc = Minecraft.getMinecraft();
                var hit = mc.objectMouseOver;
                if (!mc.inGameHasFocus || Mouse.isGrabbed()
                    || hit == null
                    || hit.typeOfHit != MovingObjectType.BLOCK
                    || hit.blockX != target.x()
                    || hit.blockY != target.y()
                    || hit.blockZ != target.z())
                    throw new AssertionError(
                        "focus=" + mc.inGameHasFocus + ", grabbed=" + Mouse.isGrabbed() + ", hit=" + hit);
            })
            .client("open inventory", c -> {
                Minecraft mc = Minecraft.getMinecraft();
                attack[0] = mc.gameSettings.keyBindAttack;
                mc.displayGuiScreen(new GuiInventory(mc.thePlayer));
            })
            // Queue the hold at client END so no idle tick can reset the attack cooldown
            .async(
                "mine immediately after Escape",
                c -> c.mainWindow()
                    .escape()
                    .thenCompose(ignored -> c.hold(attack[0], 25)))
            .client("attack released", c -> {
                if (Minecraft.getMinecraft().gameSettings.keyBindAttack.getIsKeyPressed() || Mouse.isButtonDown(0))
                    throw new AssertionError("Attack remained held");
            })
            .awaitServer("dirt mined", () -> helper.assertBlockPresent(Blocks.air, "target"))
            .succeed();
    }

    private static void restorePlayerAfterTest(GameTestHelper helper, EntityPlayerMP player) {
        GameType mode = player.theItemInWorldManager.getGameType();
        NBTTagCompound state = new NBTTagCompound();
        player.getFoodStats()
            .writeNBT(state);
        player.capabilities.writeCapabilitiesToNBT(state);
        double x = player.posX;
        double y = player.posY;
        double z = player.posZ;
        float yaw = player.rotationYaw;
        float pitch = player.rotationPitch;
        helper.afterTest(() -> {
            player.setGameType(mode);
            player.capabilities.readCapabilitiesFromNBT(state);
            player.sendPlayerAbilities();
            player.getFoodStats()
                .readNBT(state);
            player.playerNetServerHandler.setPlayerLocation(x, y, z, yaw, pitch);
        });
    }

    private static final class Probe extends GuiScreen {

        private boolean typed;
        private boolean scrolled;
        private boolean clicked;
        private boolean dragged;

        @Override
        protected void mouseClicked(int x, int y, int button) {
            clicked = x == 20 && y == 20 && button == 0 && Mouse.isButtonDown(button);
        }

        @Override
        protected void keyTyped(char character, int key) {
            typed = key == Keyboard.KEY_A && character == 'a' && Keyboard.isKeyDown(key);
        }

        @Override
        public void handleMouseInput() {
            if (Mouse.getEventDWheel() == -37) scrolled = Mouse.getDWheel() == -37;
            super.handleMouseInput();
        }

        @Override
        protected void mouseClickMove(int x, int y, int button, long elapsed) {
            dragged |= x == 60 && y == 40
                && button == 0
                && Mouse.isButtonDown(button)
                && Mouse.getX() == Mouse.getEventX()
                && Mouse.getY() == Mouse.getEventY();
        }
    }
}
