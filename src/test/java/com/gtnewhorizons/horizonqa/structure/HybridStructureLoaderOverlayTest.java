package com.gtnewhorizons.horizonqa.structure;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

public class HybridStructureLoaderOverlayTest {

    private static final String STEM = "assets/horizonqatest/horizonqastructures/snbt";
    private static final String NAME = "horizonqatest:snbt";
    private final Map<String, byte[]> files = new HashMap<>();

    @Test
    public void stagedJsonAndSnbtReplaceParentTogether() throws IOException {
        stageTemplate();
        files.put(STEM + ".snbt", "{tiles:[{id:\"Overlay\",x:0,y:0,z:0}]}".getBytes(StandardCharsets.UTF_8));
        HybridStructureTemplate template = load();
        assertEquals(2, template.getSizeX());
        assertTile("Overlay", template);
        assertEquals(
            0,
            template.getEntities()
                .tagCount());
    }

    @Test
    public void removingSidecarsDoesNotResurrectParentData() throws IOException {
        stageTemplate();
        HybridStructureTemplate template = load();
        assertNull(template.getTileEntity(0, 0, 0));
        assertEquals(
            0,
            template.getEntities()
                .tagCount());
    }

    @Test
    public void unstagedTemplateComesFromParent() throws IOException {
        HybridStructureTemplate template = load();
        assertEquals(1, template.getSizeX());
        assertTile("TestTile", template);
        assertEquals(
            1,
            template.getEntities()
                .tagCount());
    }

    @Test
    public void stagedSidecarsKeepSnbtThenCombinedThenLegacyPrecedence() throws IOException {
        stageTemplate();
        files.put(STEM + "_tiles.nbt", compressed(tiles("Legacy")));
        NBTTagCompound combined = new NBTTagCompound();
        combined.setTag("tiles", tiles("Combined"));
        files.put(STEM + ".nbt", compressed(combined));
        files.put(STEM + ".snbt", "{tiles:[{id:\"Text\",x:0,y:0,z:0}]}".getBytes(StandardCharsets.UTF_8));
        assertTile("Text", load());
        files.remove(STEM + ".snbt");
        assertTile("Combined", load());
        files.remove(STEM + ".nbt");
        assertTile("Legacy", load());
    }

    private static void assertTile(String expectedId, HybridStructureTemplate template) {
        NBTTagCompound tile = template.getTileEntity(0, 0, 0);
        assertNotNull("Missing tile " + expectedId, tile);
        assertEquals(expectedId, tile.getString("id"));
    }

    private void stageTemplate() {
        String json = "{\"size\":[2,1,1],\"palette\":{},\"layers\":[[\"..\"]]}";
        files.put(STEM + ".json", json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void deletedTemplateJsonHidesClasspathTemplate() {
        OverlayResourceLoader overlay = new OverlayResourceLoader(
            Collections.emptyMap(),
            Collections.singleton(STEM + ".json"));
        assertThrows(TemplateException.class, () -> HybridStructureLoader.load(NAME, overlay));
    }

    private HybridStructureTemplate load() throws IOException {
        return HybridStructureLoader.load(NAME, new OverlayResourceLoader(files));
    }

    private static NBTTagCompound tiles(String id) {
        NBTTagCompound tile = new NBTTagCompound();
        tile.setString("id", id);
        NBTTagCompound tiles = new NBTTagCompound();
        tiles.setTag("0,0,0", tile);
        return tiles;
    }

    private static byte[] compressed(NBTTagCompound tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(tag, bytes);
        return bytes.toByteArray();
    }
}
