package com.gtnewhorizons.horizonqa.structure;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.SchemeBlockNames;

public final class HybridStructureLoader {

    private static final Logger LOG = LogManager.getLogger("HorizonQA");
    private static final Gson GSON = new Gson();

    private HybridStructureLoader() {}

    /**
     * Loads a packaged structure template using the strict test-execution policy.
     *
     * <p>
     * Numeric ItemStack identities in legacy structure data are rejected because their meaning
     * depends on the active registry assignment.
     *
     * @param templateName namespaced template name, such as {@code examplemod:machines/ebf}
     * @return the parsed template
     * @throws IOException if the template is missing, malformed, unsupported, or unsafe to load
     */
    public static HybridStructureTemplate load(String templateName) throws IOException {
        return load(templateName, null);
    }

    /** Loads a strict test fixture, selecting one resource source for the JSON and all its sidecars. */
    public static HybridStructureTemplate load(String templateName, OverlayResourceLoader resourceLoader)
        throws IOException {
        return load(templateName, false, resourceLoader);
    }

    /**
     * Loads a template for interactive editing, honoring the one-time legacy-ID migration opt-in.
     * Test runners must use {@link #load(String)} so test execution always remains strict.
     *
     * @param templateName namespaced template name, such as {@code examplemod:machines/ebf}
     * @return the parsed template
     * @throws IOException if the template is missing, malformed, unsupported, or unsafe to load
     */
    public static HybridStructureTemplate loadForEditing(String templateName) throws IOException {
        boolean trustLegacyNumericIds = HorizonQAProperties.isInteractive()
            && HorizonQAProperties.allowLegacyNumericItemIds();
        return load(templateName, trustLegacyNumericIds);
    }

    static HybridStructureTemplate load(String templateName, boolean trustLegacyNumericIds) throws IOException {
        return load(templateName, trustLegacyNumericIds, null);
    }

    private static Function<String, InputStream> resourcesFor(String jsonPath, OverlayResourceLoader overlay) {
        if (overlay != null && overlay.hasOverlayResource(jsonPath)) {
            return overlay::openOverlayResource;
        }
        return path -> HybridStructureLoader.class.getResourceAsStream("/" + path);
    }

    private static HybridStructureTemplate load(String templateName, boolean trustLegacyNumericIds,
        OverlayResourceLoader resourceLoader) throws IOException {
        String[] parts = templateName.split(":", 2);
        if (parts.length != 2) {
            throw new TemplateException("Invalid template name (expected 'namespace:path'): " + templateName);
        }
        String stem = "assets/" + parts[0] + "/horizonqastructures/" + parts[1];
        String jsonResource = stem + ".json";
        Function<String, InputStream> resources = resourcesFor(jsonResource, resourceLoader);
        InputStream jsonStream = resources.apply(jsonResource);
        if (jsonStream == null) {
            throw new TemplateException("Structure template resource not found: /" + jsonResource);
        }

        int sizeX, sizeY, sizeZ;
        HybridStructureTemplate.PaletteEntry[] palette;
        char[] paletteKeys;
        int[][][] blockData;
        StructureAnnotations annotations;
        int formatVersion;

        try (InputStreamReader reader = new InputStreamReader(jsonStream, StandardCharsets.UTF_8)) {
            JsonObject root = GSON.fromJson(reader, JsonObject.class);
            if (root == null) {
                throw malformed(templateName, "root JSON object is empty");
            }
            formatVersion = readFormatVersion(root, templateName);

            JsonArray sizeArr = requiredArray(root, "size", templateName);
            if (sizeArr.size() != 3) {
                throw malformed(templateName, "'size' must contain exactly three numbers");
            }
            sizeX = StructureAnnotations.requiredInteger(sizeArr.get(0), templateName, "size X");
            sizeY = StructureAnnotations.requiredInteger(sizeArr.get(1), templateName, "size Y");
            sizeZ = StructureAnnotations.requiredInteger(sizeArr.get(2), templateName, "size Z");
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
                throw malformed(templateName, "'size' values must all be positive");
            }

            JsonObject paletteObj = requiredObject(root, "palette", templateName);

            List<HybridStructureTemplate.PaletteEntry> paletteList = new ArrayList<>();
            List<Character> keyList = new ArrayList<>();
            Map<Character, Integer> keyToIndex = new HashMap<>();

            paletteList.add(new HybridStructureTemplate.PaletteEntry("minecraft:air", 0));
            keyList.add(HybridStructureTemplate.AIR_KEY);
            keyToIndex.put(HybridStructureTemplate.AIR_KEY, 0);

            int paletteIdx = 1;
            for (Map.Entry<String, JsonElement> entry : paletteObj.entrySet()) {
                String keyStr = entry.getKey();
                char key = getKey(templateName, keyStr);

                JsonElement paletteValue = entry.getValue();
                if (paletteValue == null || !paletteValue.isJsonObject()) {
                    throw malformed(
                        templateName,
                        "palette key '" + keyStr + "' must map to an object with a block name");
                }
                JsonObject val = paletteValue.getAsJsonObject();
                String name = requiredString(val, "name", templateName, "palette key '" + keyStr + "'");
                int meta = val.has("meta")
                    ? StructureAnnotations
                        .requiredInteger(val.get("meta"), templateName, "palette key '" + keyStr + "' meta")
                    : 0;
                String label = null;
                if (val.has("label")) {
                    if (!isString(val.get("label"))) {
                        throw malformed(templateName, "palette key '" + keyStr + "' label must be a string");
                    }
                    label = val.get("label")
                        .getAsString();
                }
                if (SchemeBlockNames.isSchemeName(name)) {
                    if (val.has("meta")) {
                        throw malformed(
                            templateName,
                            "palette key '" + keyStr + "' names " + name + ", which takes no meta");
                    }
                    SchemeBlockNames.BlockRef ref = SchemeBlockNames.resolve(name);
                    if (ref == null) {
                        throw malformed(templateName, "palette key '" + keyStr + "' names unknown block " + name);
                    }
                    name = ref.name;
                    meta = ref.meta;
                }

                paletteList.add(new HybridStructureTemplate.PaletteEntry(name, meta, label));
                keyList.add(key);
                keyToIndex.put(key, paletteIdx);
                paletteIdx++;
            }

            palette = paletteList.toArray(new HybridStructureTemplate.PaletteEntry[0]);
            paletteKeys = new char[keyList.size()];
            for (int i = 0; i < keyList.size(); i++) {
                paletteKeys[i] = keyList.get(i);
            }

            JsonArray layersArr = requiredArray(root, "layers", templateName);
            if (layersArr.size() != sizeY) {
                throw new TemplateException(
                    "Template '" + templateName
                        + "' declares size Y="
                        + sizeY
                        + " but has "
                        + layersArr.size()
                        + " layers");
            }

            blockData = new int[sizeX][sizeY][sizeZ];

            for (int y = 0; y < sizeY; y++) {
                JsonElement layerElement = layersArr.get(y);
                if (layerElement == null || !layerElement.isJsonArray()) {
                    throw malformed(templateName, "layer y=" + y + " must be an array of rows");
                }
                JsonArray layer = layerElement.getAsJsonArray();
                if (layer.size() != sizeZ) {
                    throw new TemplateException(
                        "Template '" + templateName
                            + "' layer y="
                            + y
                            + " has "
                            + layer.size()
                            + " rows but size Z="
                            + sizeZ);
                }
                for (int z = 0; z < sizeZ; z++) {
                    JsonElement rowElement = layer.get(z);
                    if (!isString(rowElement)) {
                        throw malformed(templateName, "layer y=" + y + " row z=" + z + " must be a string");
                    }
                    String row = rowElement.getAsString();
                    if (row.length() != sizeX) {
                        throw new TemplateException(
                            "Template '" + templateName
                                + "' layer y="
                                + y
                                + " row z="
                                + z
                                + " has length "
                                + row.length()
                                + " but size X="
                                + sizeX);
                    }
                    for (int x = 0; x < sizeX; x++) {
                        char c = row.charAt(x);
                        Integer idx = keyToIndex.get(c);
                        if (idx == null) {
                            throw new TemplateException(
                                "Unknown palette key '" + c
                                    + "' at ("
                                    + x
                                    + ","
                                    + y
                                    + ","
                                    + z
                                    + ") in template '"
                                    + templateName
                                    + "'");
                        }
                        blockData[x][y][z] = idx;
                    }
                }
            }

            annotations = StructureAnnotations.fromJson(root, templateName, sizeX, sizeY, sizeZ);
        } catch (RuntimeException e) {
            throw new TemplateException("Malformed template '" + templateName + "': " + errorMessage(e), e);
        }

        StructureNbt.StructureData structureData = readStructureData(templateName, stem, resources);
        NBTTagCompound tileData = PortableItemStackNbt
            .decodeForRuntime(structureData.tileData(), formatVersion, trustLegacyNumericIds, templateName, "$.tiles");
        NBTTagCompound entityData = PortableItemStackNbt
            .decodeForRuntime(structureData.entityData(), formatVersion, trustLegacyNumericIds, templateName, "$");

        LOG.debug(
            "Loaded template '{}' (format {}, {}x{}x{}, {} palette entries, {} entities)",
            templateName,
            formatVersion,
            sizeX,
            sizeY,
            sizeZ,
            palette.length - 1,
            StructureNbt.entityCount(entityData));
        return new HybridStructureTemplate(
            sizeX,
            sizeY,
            sizeZ,
            palette,
            paletteKeys,
            blockData,
            tileData,
            entityData,
            annotations);
    }

    private static StructureNbt.StructureData readStructureData(String templateName, String stem,
        Function<String, InputStream> resources) throws TemplateException {
        String snbtResource = stem + ".snbt";
        NBTTagCompound snbtData = readOptionalSnbt(templateName, snbtResource, resources);
        if (snbtData != null) {
            return StructureNbt.splitCombined(snbtData, templateName, snbtResource);
        }

        String combinedNbtResource = stem + ".nbt";
        NBTTagCompound combinedNbt = readOptionalCompressedNbt(
            templateName,
            combinedNbtResource,
            "structure data",
            resources);
        if (combinedNbt != null) {
            return StructureNbt.splitCombined(combinedNbt, templateName, combinedNbtResource);
        }

        NBTTagCompound tileData = readOptionalCompressedNbt(
            templateName,
            stem + "_tiles.nbt",
            "legacy tile entity data",
            resources);
        NBTTagCompound entityData = readOptionalCompressedNbt(
            templateName,
            stem + "_entities.nbt",
            "legacy entity data",
            resources);
        return new StructureNbt.StructureData(tileData, entityData);
    }

    private static NBTTagCompound readOptionalSnbt(String templateName, String resource,
        Function<String, InputStream> resources) throws TemplateException {
        InputStream snbtStream = resources.apply(resource);
        if (snbtStream == null) {
            return null;
        }
        try {
            return StructureNbt.parseSnbt(readUtf8(snbtStream), templateName, resource);
        } catch (IOException e) {
            throw new TemplateException(
                "Template '" + templateName + "' has unreadable structure data " + resource + ": " + errorMessage(e),
                e);
        } finally {
            try {
                snbtStream.close();
            } catch (IOException ignored) {}
        }
    }

    private static NBTTagCompound readOptionalCompressedNbt(String templateName, String resource, String description,
        Function<String, InputStream> resources) throws TemplateException {
        InputStream nbtStream = resources.apply(resource);
        if (nbtStream != null) {
            try {
                return CompressedStreamTools.readCompressed(nbtStream);
            } catch (IOException | RuntimeException e) {
                throw new TemplateException(
                    "Template '" + templateName
                        + "' has unreadable "
                        + description
                        + " "
                        + resource
                        + ": "
                        + errorMessage(e),
                    e);
            } finally {
                try {
                    nbtStream.close();
                } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private static String readUtf8(InputStream inputStream) throws IOException {
        StringBuilder builder = new StringBuilder();
        char[] buffer = new char[4096];
        try (Reader reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                builder.append(buffer, 0, read);
            }
        }
        return builder.toString();
    }

    private static char getKey(String templateName, String keyStr) throws TemplateException {
        char key = keyStr.length() == 1 ? keyStr.charAt(0) : 0;
        if (Character.isISOControl(key) || Character.isSurrogate(key)) {
            throw malformed(templateName, "palette key '" + keyStr + "' must be a single printable character");
        }
        if (key == HybridStructureTemplate.AIR_KEY) {
            throw new TemplateException(
                "Template '" + templateName
                    + "' palette must not use reserved air key '"
                    + HybridStructureTemplate.AIR_KEY
                    + "'");
        }
        return key;
    }

    private static boolean isString(JsonElement element) {
        return element != null && element.isJsonPrimitive()
            && element.getAsJsonPrimitive()
                .isString();
    }

    private static int readFormatVersion(JsonObject root, String templateName) throws TemplateException {
        JsonElement element = root.get("format_version");
        if (element == null) {
            return HybridStructureTemplate.LEGACY_FORMAT_VERSION;
        }
        if (!element.isJsonPrimitive()) {
            throw malformed(templateName, "'format_version' must be an integer");
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isNumber()) {
            throw malformed(templateName, "'format_version' must be an integer");
        }

        final int formatVersion;
        try {
            formatVersion = primitive.getAsBigDecimal()
                .intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw malformed(templateName, "'format_version' must be an integer");
        }
        if (formatVersion != HybridStructureTemplate.LEGACY_FORMAT_VERSION
            && formatVersion != HybridStructureTemplate.CURRENT_FORMAT_VERSION) {
            throw new TemplateException(
                "Template '" + templateName
                    + "' uses unsupported format_version "
                    + formatVersion
                    + " (supported versions: 1 and 2)");
        }
        return formatVersion;
    }

    private static JsonArray requiredArray(JsonObject root, String name, String templateName) throws TemplateException {
        JsonElement element = root.get(name);
        if (element == null || !element.isJsonArray()) {
            throw malformed(templateName, "missing or invalid '" + name + "' array");
        }
        return element.getAsJsonArray();
    }

    private static JsonObject requiredObject(JsonObject root, String name, String templateName)
        throws TemplateException {
        JsonElement element = root.get(name);
        if (element == null || !element.isJsonObject()) {
            throw malformed(templateName, "missing or invalid '" + name + "' object");
        }
        return element.getAsJsonObject();
    }

    private static String requiredString(JsonObject root, String name, String templateName, String context)
        throws TemplateException {
        JsonElement element = root.get(name);
        if (!isString(element)) {
            throw malformed(templateName, context + " is missing string field '" + name + "'");
        }
        String value = element.getAsString();
        if (value.trim()
            .isEmpty()) {
            throw malformed(templateName, context + " has empty string field '" + name + "'");
        }
        return value;
    }

    private static TemplateException malformed(String templateName, String message) {
        return new TemplateException("Malformed template '" + templateName + "': " + message);
    }

    private static String errorMessage(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass()
            .getName() : message;
    }
}
