package com.gtnewhorizons.horizonqa.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.input.Keyboard;

/** Exercises LWJGL 2's native event layout through its own keyboard reader. */
public class Lwjgl2InputTest {

    @Test
    public void forwardAndSprintReachKeyboardNextInOrder() throws Exception {
        Object original = FieldUtils.readDeclaredStaticField(Keyboard.class, "readBuffer", true);
        Object created = FieldUtils.readDeclaredStaticField(Keyboard.class, "created", true);
        ByteBuffer keys = (ByteBuffer) FieldUtils.readDeclaredStaticField(Keyboard.class, "keyDownBuffer", true);
        byte forward = keys.get(Keyboard.KEY_W);
        byte sprint = keys.get(Keyboard.KEY_LCONTROL);
        try {
            ByteBuffer events = BufferUtils.createByteBuffer(Keyboard.EVENT_SIZE);
            events.limit(0);
            FieldUtils.writeDeclaredStaticField(Keyboard.class, "readBuffer", events, true);
            FieldUtils.writeDeclaredStaticField(Keyboard.class, "created", true, true);
            Lwjgl2Input input = new Lwjgl2Input();
            input.key(Keyboard.KEY_W, 'w', true);
            input.key(Keyboard.KEY_LCONTROL, (char) 0, true);
            assertTrue(Keyboard.next());
            assertEquals(Keyboard.KEY_W, Keyboard.getEventKey());
            assertTrue(Keyboard.getEventKeyState());
            input.key(Keyboard.KEY_W, 'w', false);
            assertTrue(Keyboard.next());
            assertEquals(Keyboard.KEY_LCONTROL, Keyboard.getEventKey());
            assertTrue(Keyboard.getEventKeyState());
            assertTrue(Keyboard.next());
            assertEquals(Keyboard.KEY_W, Keyboard.getEventKey());
            assertFalse(Keyboard.getEventKeyState());
            assertFalse(Keyboard.next());
        } finally {
            keys.put(Keyboard.KEY_W, forward);
            keys.put(Keyboard.KEY_LCONTROL, sprint);
            FieldUtils.writeDeclaredStaticField(Keyboard.class, "readBuffer", original, true);
            FieldUtils.writeDeclaredStaticField(Keyboard.class, "created", created, true);
        }
    }
}
