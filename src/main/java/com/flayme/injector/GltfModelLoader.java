package com.flayme.injector;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads and validates the structural part of an external-resource glTF 2.0
 * document. This is not yet a vertex decoder or Minecraft renderer.
 *
 * Supported in this first stage:
 * - JSON glTF 2.0 documents;
 * - external .bin buffers and external image files;
 * - bufferViews, non-sparse accessors, meshes, nodes, textures and materials;
 * - the default scene and its root nodes.
 *
 * Deliberately unsupported for now: GLB, data URIs, sparse accessors,
 * images embedded in bufferViews, and texture sources supplied only through
 * extensions (for example KHR_texture_basisu).
 */
public final class GltfModelLoader {

    private GltfModelLoader() {}

    public record BufferView(
            int buffer,
            int byteOffset,
            int byteLength,
            int byteStride,
            int target
    ) {}

    public record Accessor(
            int bufferView,
            int byteOffset,
            int componentType,
            int count,
            String type,
            boolean normalized
    ) {}

    public record Primitive(
            Map<String, Integer> attributes,
            int indices,
            int material,
            int mode
    ) {}

    public record Mesh(String name, List<Primitive> primitives) {}

    public record Node(
            String name,
            int mesh,
            List<Integer> children,
            List<Double> translation,
            List<Double> rotation,
            List<Double> scale,
            List<Double> matrix
    ) {}

    public record Texture(int source, int sampler) {}

    public record Material(
            String name,
            int baseColorTexture,
            int metallicRoughnessTexture,
            int normalTexture,
            int occlusionTexture,
            int emissiveTexture
    ) {}

    public record GltfDocument(
            Path source,
            List<byte[]> buffers,
            List<Path> images,
            List<BufferView> bufferViews,
            List<Accessor> accessors,
            List<Mesh> meshes,
            List<Node> nodes,
            List<Texture> textures,
            List<Material> materials,
            List<Integer> sceneRoots
    ) {}

    public static GltfDocument load(Path file) throws IOException {
        if (file == null) {
            throw new IOException("GLTF file path is null");
        }

        Path source = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source)) {
            throw new IOException("GLTF file not found: " + source);
        }

        JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(source));
            if (!parsed.isJsonObject()) {
                throw new IOException("GLTF root must be a JSON object");
            }
            root = parsed.getAsJsonObject();
        } catch (JsonParseException exception) {
            throw new IOException("Invalid GLTF JSON: " + source, exception);
        }

        JsonObject asset = requiredObject(root, "asset", "root");
        String version = requiredString(asset, "version", "asset");
        if (!version.startsWith("2.")) {
            throw new IOException("Only glTF 2.0 is supported; found: " + version);
        }

        Path directory = source.getParent();
        List<byte[]> buffers = loadBuffers(root, directory);
        List<Path> images = loadImages(root, directory);
        List<BufferView> bufferViews = loadBufferViews(root, buffers);
        List<Accessor> accessors = loadAccessors(root, bufferViews);
        List<Mesh> meshes = loadMeshes(root, accessors, bufferViews);
        List<Node> nodes = loadNodes(root, meshes.size());
        int[] parentCounts = validateNodeHierarchy(nodes);
        List<Texture> textures = loadTextures(root, images.size());
        List<Material> materials = loadMaterials(root, textures.size());
        validatePrimitiveMaterials(meshes, materials.size());
        List<Integer> sceneRoots = loadSceneRoots(root, nodes.size(), parentCounts);

        FlaymeVehicleInjector.LOGGER.info(
                "Loaded glTF structure: {} buffers, {} bufferViews, {} accessors, "
                        + "{} meshes, {} nodes, {} images, {} textures, {} materials",
                buffers.size(), bufferViews.size(), accessors.size(), meshes.size(),
                nodes.size(), images.size(), textures.size(), materials.size()
        );

        return new GltfDocument(
                source,
                List.copyOf(buffers),
                List.copyOf(images),
                List.copyOf(bufferViews),
                List.copyOf(accessors),
                List.copyOf(meshes),
                List.copyOf(nodes),
                List.copyOf(textures),
                List.copyOf(materials),
                List.copyOf(sceneRoots)
        );
    }

    private static List<byte[]> loadBuffers(JsonObject root, Path directory)
            throws IOException {
        List<byte[]> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "buffers", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "buffers[" + i + "]";
            JsonObject buffer = asObject(array.get(i), label);
            String uri = requiredString(buffer, "uri", label);
            if (uri.startsWith("data:")) {
                throw new IOException(label + ": data URI buffers are not supported yet");
            }

            int expectedLength = requiredPositiveInt(buffer, "byteLength", label);
            Path path = resolveExternalResource(directory, uri);
            if (!Files.isRegularFile(path)) {
                throw new IOException("Buffer file not found: " + path);
            }

            byte[] data = Files.readAllBytes(path);
            if (data.length < expectedLength) {
                throw new IOException(label + " is shorter than its declared byteLength");
            }
            result.add(data);
        }
        return result;
    }

    private static List<Path> loadImages(JsonObject root, Path directory)
            throws IOException {
        List<Path> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "images", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "images[" + i + "]";
            JsonObject image = asObject(array.get(i), label);
            if (!image.has("uri")) {
                throw new IOException(label + ": images in bufferViews are not supported yet");
            }

            String uri = requiredString(image, "uri", label);
            if (uri.startsWith("data:")) {
                throw new IOException(label + ": data URI images are not supported yet");
            }

            Path path = resolveExternalResource(directory, uri);
            if (!Files.isRegularFile(path)) {
                throw new IOException("Image file not found: " + path);
            }
            result.add(path);
        }
        return result;
    }

    private static Path resolveExternalResource(Path directory, String uri)
            throws IOException {
        try {
            URI parsed = URI.create(uri);
            if (parsed.isAbsolute() || parsed.getQuery() != null
                    || parsed.getFragment() != null || parsed.getPath() == null
                    || parsed.getPath().isBlank()) {
                throw new IOException("Invalid external resource URI: " + uri);
            }

            Path normalizedDirectory = directory.toAbsolutePath().normalize();
            Path resolved = normalizedDirectory.resolve(parsed.getPath()).normalize();
            if (!resolved.startsWith(normalizedDirectory)) {
                throw new IOException("Resource path escapes model directory: " + uri);
            }
            return resolved;
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid resource URI: " + uri, exception);
        }
    }

    private static List<BufferView> loadBufferViews(
            JsonObject root, List<byte[]> buffers
    ) throws IOException {
        List<BufferView> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "bufferViews", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "bufferViews[" + i + "]";
            JsonObject view = asObject(array.get(i), label);
            int bufferIndex = requiredNonNegativeInt(view, "buffer", label);
            checkIndex(bufferIndex, buffers.size(), label + " buffer");

            int offset = optionalNonNegativeInt(view, "byteOffset", 0, label);
            int length = requiredPositiveInt(view, "byteLength", label);
            int stride = optionalNonNegativeInt(view, "byteStride", 0, label);
            int target = optionalNonNegativeInt(view, "target", 0, label);

            if (stride != 0 && (stride < 4 || stride > 252 || stride % 4 != 0)) {
                throw new IOException(label + " has invalid byteStride: " + stride);
            }
            if (target != 0 && target != 34962 && target != 34963) {
                throw new IOException(label + " has invalid target: " + target);
            }
            if ((long) offset + length > buffers.get(bufferIndex).length) {
                throw new IOException(label + " exceeds its referenced buffer");
            }
            result.add(new BufferView(bufferIndex, offset, length, stride, target));
        }
        return result;
    }

    private static List<Accessor> loadAccessors(
            JsonObject root, List<BufferView> bufferViews
    ) throws IOException {
        List<Accessor> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "accessors", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "accessors[" + i + "]";
            JsonObject accessor = asObject(array.get(i), label);
            if (accessor.has("sparse")) {
                throw new IOException(label + ": sparse accessors are not supported yet");
            }
            if (!accessor.has("bufferView")) {
                throw new IOException(label + ": accessors without bufferView are not supported yet");
            }

            int viewIndex = requiredNonNegativeInt(accessor, "bufferView", label);
            checkIndex(viewIndex, bufferViews.size(), label + " bufferView");
            int offset = optionalNonNegativeInt(accessor, "byteOffset", 0, label);
            int componentType = requiredInt(accessor, "componentType", label);
            int count = requiredPositiveInt(accessor, "count", label);
            String type = requiredString(accessor, "type", label);
            boolean normalized = optionalBoolean(accessor, "normalized", false, label);

            int componentSize = componentSize(componentType, label);
            int components = componentCount(type, label);
            if (normalized && (componentType == 5125 || componentType == 5126)) {
                throw new IOException(label + ": normalized is not valid for this componentType");
            }

            int elementSize = accessorElementSize(type, componentSize);
            BufferView view = bufferViews.get(viewIndex);
            long absoluteAccessorOffset = (long) view.byteOffset() + offset;
            if (absoluteAccessorOffset % componentSize != 0) {
                throw new IOException(label + " absolute byte offset is not component-aligned");
            }

            int stride = view.byteStride() == 0 ? elementSize : view.byteStride();
            if (stride < elementSize || stride % componentSize != 0) {
                throw new IOException(label + " is incompatible with bufferView byteStride");
            }
            long requiredBytes = (long) offset + (long) stride * (count - 1) + elementSize;
            if (requiredBytes > view.byteLength()) {
                throw new IOException(label + " data exceeds its bufferView");
            }

            validateAccessorMinMax(accessor, components, label);
            result.add(new Accessor(viewIndex, offset, componentType, count, type, normalized));
        }
        return result;
    }

    private static List<Mesh> loadMeshes(
            JsonObject root, List<Accessor> accessors, List<BufferView> bufferViews
    ) throws IOException {
        List<Mesh> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "meshes", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "meshes[" + i + "]";
            JsonObject mesh = asObject(array.get(i), label);
            JsonArray primitiveArray = requiredArray(mesh, "primitives", label);
            if (primitiveArray.isEmpty()) {
                throw new IOException(label + " must contain at least one primitive");
            }
            List<Primitive> primitives = new ArrayList<>();

            for (int p = 0; p < primitiveArray.size(); p++) {
                String pLabel = label + ".primitives[" + p + "]";
                JsonObject primitive = asObject(primitiveArray.get(p), pLabel);
                JsonObject attributes = requiredObject(primitive, "attributes", pLabel);
                if (attributes.size() == 0) {
                    throw new IOException(pLabel + " has no attributes");
                }

                Map<String, Integer> attributeMap = new LinkedHashMap<>();
                int vertexCount = -1;
                for (Map.Entry<String, JsonElement> entry : attributes.entrySet()) {
                    int accessorIndex = readNonNegativeInt(
                            entry.getValue(), pLabel + " attribute " + entry.getKey()
                    );
                    checkIndex(accessorIndex, accessors.size(), "attribute accessor");
                    Accessor accessor = accessors.get(accessorIndex);
                    if (vertexCount == -1) vertexCount = accessor.count();
                    else if (accessor.count() != vertexCount) {
                        throw new IOException(pLabel + " attribute counts do not match");
                    }
                    validateAttribute(entry.getKey(), accessor, pLabel);
                    attributeMap.put(entry.getKey(), accessorIndex);
                }
                if (!attributeMap.containsKey("POSITION")) {
                    throw new IOException(pLabel + " is missing POSITION attribute");
                }

                int indices = primitive.has("indices")
                        ? requiredNonNegativeInt(primitive, "indices", pLabel) : -1;
                if (indices != -1) {
                    checkIndex(indices, accessors.size(), "indices accessor");
                    Accessor indexAccessor = accessors.get(indices);
                    if (!"SCALAR".equals(indexAccessor.type())
                            || (indexAccessor.componentType() != 5121
                            && indexAccessor.componentType() != 5123
                            && indexAccessor.componentType() != 5125)
                            || indexAccessor.normalized()) {
                        throw new IOException(pLabel + " has an invalid indices accessor");
                    }
                    BufferView indexView = bufferViews.get(indexAccessor.bufferView());
                    if (indexView.byteStride() != 0) {
                        throw new IOException(pLabel + " indices bufferView cannot define byteStride");
                    }
                }

                int material = primitive.has("material")
                        ? requiredNonNegativeInt(primitive, "material", pLabel) : -1;
                int mode = optionalNonNegativeInt(primitive, "mode", 4, pLabel);
                if (mode > 6) throw new IOException(pLabel + " has invalid primitive mode: " + mode);

                primitives.add(new Primitive(Map.copyOf(attributeMap), indices, material, mode));
            }

            String name = mesh.has("name") ? requiredString(mesh, "name", label) : "";
            result.add(new Mesh(name, List.copyOf(primitives)));
        }
        return result;
    }

    private static void validateAttribute(String semantic, Accessor accessor, String label)
            throws IOException {
        switch (semantic) {
            case "POSITION" -> {
                if (!"VEC3".equals(accessor.type()) || accessor.componentType() != 5126
                        || accessor.normalized()) {
                    throw new IOException(label + " POSITION must be a non-normalized FLOAT VEC3");
                }
            }
            case "NORMAL" -> {
                if (!"VEC3".equals(accessor.type()) || accessor.componentType() != 5126
                        || accessor.normalized()) {
                    throw new IOException(label + " NORMAL must be a non-normalized FLOAT VEC3");
                }
            }
            case "TANGENT" -> {
                if (!"VEC4".equals(accessor.type()) || accessor.componentType() != 5126
                        || accessor.normalized()) {
                    throw new IOException(label + " TANGENT must be a non-normalized FLOAT VEC4");
                }
            }
            default -> {
                // Additional semantics and custom attributes are retained for later stages.
            }
        }
    }

    private static List<Node> loadNodes(JsonObject root, int meshCount) throws IOException {
        List<Node> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "nodes", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "nodes[" + i + "]";
            JsonObject node = asObject(array.get(i), label);
            int mesh = node.has("mesh")
                    ? requiredNonNegativeInt(node, "mesh", label) : -1;
            if (mesh != -1) checkIndex(mesh, meshCount, label + " mesh");

            List<Integer> children = new ArrayList<>();
            JsonArray childArray = optionalArray(node, "children", label);
            if (childArray != null) {
                for (JsonElement child : childArray) {
                    children.add(readNonNegativeInt(child, label + " child"));
                }
            }

            List<Double> translation = numberList(node, "translation", 3, label);
            List<Double> rotation = numberList(node, "rotation", 4, label);
            List<Double> scale = numberList(node, "scale", 3, label);
            List<Double> matrix = numberList(node, "matrix", 16, label);
            if (!matrix.isEmpty()
                    && (!translation.isEmpty() || !rotation.isEmpty() || !scale.isEmpty())) {
                throw new IOException(label + " cannot define both matrix and TRS transforms");
            }

            String name = node.has("name") ? requiredString(node, "name", label) : "";
            result.add(new Node(name, mesh, List.copyOf(children), translation,
                    rotation, scale, matrix));
        }

        for (int parent = 0; parent < result.size(); parent++) {
            for (int child : result.get(parent).children()) {
                checkIndex(child, result.size(), "child node");
                if (child == parent) throw new IOException("Node " + parent + " cannot be its own child");
            }
        }
        return result;
    }

    private static int[] validateNodeHierarchy(List<Node> nodes) throws IOException {
        int[] parentCounts = new int[nodes.size()];
        for (Node node : nodes) {
            for (int child : node.children()) {
                parentCounts[child]++;
                if (parentCounts[child] > 1) {
                    throw new IOException("Node " + child + " is referenced by multiple parents");
                }
            }
        }

        byte[] states = new byte[nodes.size()];
        for (int i = 0; i < nodes.size(); i++) visitNode(i, nodes, states);
        return parentCounts;
    }

    private static void visitNode(int index, List<Node> nodes, byte[] states)
            throws IOException {
        if (states[index] == 1) throw new IOException("Cycle detected in node hierarchy at node " + index);
        if (states[index] == 2) return;
        states[index] = 1;
        for (int child : nodes.get(index).children()) visitNode(child, nodes, states);
        states[index] = 2;
    }

    private static List<Texture> loadTextures(JsonObject root, int imageCount)
            throws IOException {
        List<Texture> result = new ArrayList<>();
        JsonArray samplers = optionalArray(root, "samplers", "root");
        JsonArray array = optionalArray(root, "textures", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "textures[" + i + "]";
            JsonObject texture = asObject(array.get(i), label);
            if (!texture.has("source")) {
                throw new IOException(label + ": source is missing or supplied by an unsupported extension");
            }
            int source = requiredNonNegativeInt(texture, "source", label);
            checkIndex(source, imageCount, label + " image source");

            int sampler = texture.has("sampler")
                    ? requiredNonNegativeInt(texture, "sampler", label) : -1;
            if (sampler != -1) checkIndex(sampler, samplers == null ? 0 : samplers.size(), label + " sampler");
            result.add(new Texture(source, sampler));
        }
        return result;
    }

    private static List<Material> loadMaterials(JsonObject root, int textureCount)
            throws IOException {
        List<Material> result = new ArrayList<>();
        JsonArray array = optionalArray(root, "materials", "root");
        if (array == null) return result;

        for (int i = 0; i < array.size(); i++) {
            String label = "materials[" + i + "]";
            JsonObject material = asObject(array.get(i), label);
            JsonObject pbr = material.has("pbrMetallicRoughness")
                    ? requiredObject(material, "pbrMetallicRoughness", label) : new JsonObject();

            int baseColor = textureIndex(pbr, "baseColorTexture", label);
            int metallicRoughness = textureIndex(pbr, "metallicRoughnessTexture", label);
            int normal = textureIndex(material, "normalTexture", label);
            int occlusion = textureIndex(material, "occlusionTexture", label);
            int emissive = textureIndex(material, "emissiveTexture", label);

            validateTextureReference(baseColor, textureCount, label);
            validateTextureReference(metallicRoughness, textureCount, label);
            validateTextureReference(normal, textureCount, label);
            validateTextureReference(occlusion, textureCount, label);
            validateTextureReference(emissive, textureCount, label);

            String name = material.has("name") ? requiredString(material, "name", label) : "";
            result.add(new Material(name, baseColor, metallicRoughness,
                    normal, occlusion, emissive));
        }
        return result;
    }

    private static int textureIndex(JsonObject object, String key, String label)
            throws IOException {
        if (!object.has(key)) return -1;
        JsonObject info = requiredObject(object, key, label);
        return requiredNonNegativeInt(info, "index", label + "." + key);
    }

    private static void validateTextureReference(int index, int textureCount, String label)
            throws IOException {
        if (index != -1) checkIndex(index, textureCount, label + " texture");
    }

    private static void validatePrimitiveMaterials(List<Mesh> meshes, int materialCount)
            throws IOException {
        for (int m = 0; m < meshes.size(); m++) {
            List<Primitive> primitives = meshes.get(m).primitives();
            for (int p = 0; p < primitives.size(); p++) {
                int material = primitives.get(p).material();
                if (material != -1) checkIndex(material, materialCount,
                        "mesh " + m + " primitive " + p + " material");
            }
        }
    }

    private static List<Integer> loadSceneRoots(
            JsonObject root, int nodeCount, int[] parentCounts
    ) throws IOException {
        List<Integer> result = new ArrayList<>();
        JsonArray scenes = optionalArray(root, "scenes", "root");
        if (scenes == null || scenes.isEmpty()) {
            if (root.has("scene")) throw new IOException("Default scene is set, but scenes are missing or empty");
            return result;
        }

        int sceneIndex = root.has("scene")
                ? requiredNonNegativeInt(root, "scene", "root") : 0;
        checkIndex(sceneIndex, scenes.size(), "scene");
        JsonObject scene = asObject(scenes.get(sceneIndex), "scenes[" + sceneIndex + "]");
        JsonArray roots = optionalArray(scene, "nodes", "scenes[" + sceneIndex + "]");
        if (roots != null) {
            for (JsonElement element : roots) {
                int index = readNonNegativeInt(element, "scene root node");
                checkIndex(index, nodeCount, "scene root node");
                if (parentCounts[index] != 0) {
                    throw new IOException("Scene root node " + index + " already has a parent");
                }
                if (result.contains(index)) throw new IOException("Duplicate scene root node: " + index);
                result.add(index);
            }
        }
        return result;
    }

    private static List<Double> numberList(
            JsonObject object, String key, int expectedSize, String label
    ) throws IOException {
        if (!object.has(key)) return List.of();
        JsonArray array = requiredArray(object, key, label);
        if (array.size() != expectedSize) {
            throw new IOException(label + "." + key + " must contain " + expectedSize + " numbers");
        }

        List<Double> result = new ArrayList<>();
        for (JsonElement element : array) {
            double value;
            try {
                if (element == null || !element.isJsonPrimitive()
                        || !element.getAsJsonPrimitive().isNumber()) {
                    throw new IOException(label + "." + key + " contains a non-number");
                }
                value = element.getAsDouble();
            } catch (NumberFormatException exception) {
                throw new IOException(label + "." + key + " contains an invalid number", exception);
            }
            if (!Double.isFinite(value)) throw new IOException(label + "." + key + " contains a non-finite number");
            result.add(value);
        }
        return List.copyOf(result);
    }

    private static void validateAccessorMinMax(JsonObject accessor, int componentCount, String label)
            throws IOException {
        for (String key : List.of("min", "max")) {
            if (!accessor.has(key)) continue;
            JsonArray values = requiredArray(accessor, key, label);
            if (values.size() != componentCount) {
                throw new IOException(label + "." + key + " has the wrong number of components");
            }
            for (JsonElement value : values) {
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                        || !Double.isFinite(value.getAsDouble())) {
                    throw new IOException(label + "." + key + " contains an invalid number");
                }
            }
        }
    }

    private static int accessorElementSize(String type, int componentSize)
            throws IOException {
        return switch (type) {
            case "SCALAR" -> componentSize;
            case "VEC2" -> 2 * componentSize;
            case "VEC3" -> 3 * componentSize;
            case "VEC4" -> 4 * componentSize;
            case "MAT2" -> 2 * alignMatrixColumn(2 * componentSize);
            case "MAT3" -> 3 * alignMatrixColumn(3 * componentSize);
            case "MAT4" -> 4 * alignMatrixColumn(4 * componentSize);
            default -> throw new IOException("Invalid accessor type: " + type);
        };
    }

    private static int alignMatrixColumn(int columnSize) {
        return (columnSize + 3) & ~3;
    }

    private static int componentCount(String type, String label) throws IOException {
        return switch (type) {
            case "SCALAR" -> 1;
            case "VEC2" -> 2;
            case "VEC3" -> 3;
            case "VEC4", "MAT2" -> 4;
            case "MAT3" -> 9;
            case "MAT4" -> 16;
            default -> throw new IOException(label + " has invalid accessor type: " + type);
        };
    }

    private static int componentSize(int type, String label) throws IOException {
        return switch (type) {
            case 5120, 5121 -> 1;
            case 5122, 5123 -> 2;
            case 5125, 5126 -> 4;
            default -> throw new IOException(label + " has invalid componentType: " + type);
        };
    }

    private static JsonArray optionalArray(JsonObject object, String key, String label)
            throws IOException {
        if (!object.has(key)) return null;
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonArray()) throw new IOException(label + "." + key + " must be an array");
        return element.getAsJsonArray();
    }

    private static JsonArray requiredArray(JsonObject object, String key, String label)
            throws IOException {
        JsonArray array = optionalArray(object, key, label);
        if (array == null) throw new IOException(label + " is missing array " + key);
        return array;
    }

    private static JsonObject requiredObject(JsonObject object, String key, String label)
            throws IOException {
        if (!object.has(key) || !object.get(key).isJsonObject()) throw new IOException(label + " is missing object " + key);
        return object.getAsJsonObject(key);
    }

    private static JsonObject asObject(JsonElement element, String label) throws IOException {
        if (element == null || !element.isJsonObject()) throw new IOException(label + " must be an object");
        return element.getAsJsonObject();
    }

    private static String requiredString(JsonObject object, String key, String label)
            throws IOException {
        if (!object.has(key) || !object.get(key).isJsonPrimitive()
                || !object.getAsJsonPrimitive(key).isString()) {
            throw new IOException(label + " is missing string " + key);
        }
        return object.get(key).getAsString();
    }

    private static boolean optionalBoolean(JsonObject object, String key, boolean fallback, String label)
            throws IOException {
        if (!object.has(key)) return fallback;
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IOException(label + "." + key + " must be a boolean");
        }
        return value.getAsBoolean();
    }

    private static int requiredInt(JsonObject object, String key, String label)
            throws IOException {
        if (!object.has(key)) throw new IOException(label + " is missing " + key);
        return readInt(object.get(key), label + "." + key);
    }

    private static int requiredNonNegativeInt(JsonObject object, String key, String label)
            throws IOException {
        int value = requiredInt(object, key, label);
        if (value < 0) throw new IOException(label + "." + key + " cannot be negative");
        return value;
    }

    private static int requiredPositiveInt(JsonObject object, String key, String label)
            throws IOException {
        int value = requiredInt(object, key, label);
        if (value <= 0) throw new IOException(label + "." + key + " must be positive");
        return value;
    }

    private static int optionalNonNegativeInt(JsonObject object, String key, int fallback, String label)
            throws IOException {
        return object.has(key) ? requiredNonNegativeInt(object, key, label) : fallback;
    }

    private static int readNonNegativeInt(JsonElement element, String label)
            throws IOException {
        int value = readInt(element, label);
        if (value < 0) throw new IOException(label + " cannot be negative");
        return value;
    }

    private static int readInt(JsonElement element, String label) throws IOException {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IOException(label + " must be an integer");
        }
        try {
            double number = element.getAsDouble();
            if (!Double.isFinite(number) || number != Math.rint(number)
                    || number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
                throw new IOException(label + " must be a valid 32-bit integer");
            }
            return (int) number;
        } catch (NumberFormatException exception) {
            throw new IOException(label + " must be an integer", exception);
        }
    }

    private static void checkIndex(int index, int size, String description)
            throws IOException {
        if (index < 0 || index >= size) {
            throw new IOException("Invalid " + description + " index: " + index);
        }
    }
}
