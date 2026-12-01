package org.janelia.render.client.multisem;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.janelia.alignment.json.JsonUtils;
import org.janelia.alignment.spec.LeafTransformSpec;
import org.janelia.alignment.spec.ListTransformSpec;
import org.janelia.alignment.spec.ResolvedTileSpecCollection;
import org.janelia.alignment.spec.TileSpec;
import org.janelia.alignment.spec.TransformSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The SOFIMA stitch fixes for one slab: restitched layers whose tiles get a replacement for one transform in their
 * transform list (for multi-SEM, the {@code AffineModel2D} after the {@code ExponentialFunctionOffsetTransform}
 * becomes a tile-local {@code DisplacementFieldTransform} followed by a translation).
 * <p>
 * The fixes live under a base URI holding a {@code manifest.json} that lists every fixed layer as
 * {@code { "layer": "w61_s077_r00_layer10", "slab": "w61_s077_r00", "layer_z_0based": 10, "render_z_1based": 11 }},
 * and one {@code <layer>/transforms.json} per layer that maps each tile's mipmap level 0 image URL to the
 * replacement spec list.
 * <p>
 * A layer's z is derived like the SOFIMA field's z-slice index: {@code layer_z_0based} counts from the stack's
 * {@code minZ}. Everything about a fix is checked before it is applied (layer z, the transform being replaced and
 * the one before it, and a one-to-one match of tiles and mapping entries), so a mismatch fails the import rather
 * than leaving a partly fixed layer.
 */
public class SofimaStitchFix {

    /** Replacement spec lists for one layer, keyed by tile image URL, plus where they go in the transform list. */
    private record LayerFix(String layerName,
                            int replacedIndex,
                            String replacedClassName,
                            String precedingClassName,
                            Map<String, List<TransformSpec>> imageUrlToSpecs) {
    }

    private final String slab;
    private final Map<Double, LayerFix> zToLayerFix;

    private SofimaStitchFix(final String slab,
                            final Map<Double, LayerFix> zToLayerFix) {
        this.slab = slab;
        this.zToLayerFix = zToLayerFix;
    }

    /**
     * Loads all stitch fixes for one slab.
     *
     * @param  stitchFixUri  base URI holding manifest.json and one directory per fixed layer
     *                       (gs://, file:// or a plain local path).
     * @param  slab          slab name as it appears in the manifest (e.g. w61_s077_r00).
     * @param  stackMinZ     minimum z of the source stack, which layer_z_0based counts from.
     *
     * @return the fixes for the slab (empty if the manifest lists none for it).
     *
     * @throws IllegalArgumentException
     *   if the manifest or a layer's transforms.json cannot be read or is inconsistent.
     */
    public static SofimaStitchFix load(final String stitchFixUri,
                                       final String slab,
                                       final double stackMinZ)
            throws IllegalArgumentException {

        final String baseUri = stitchFixUri.replaceAll("/+$", "");
        final String manifestUri = baseUri + "/manifest.json";
        final JsonNode manifest = readJson(manifestUri);

        final Map<Double, LayerFix> zToLayerFix = new TreeMap<>();
        for (final JsonNode layer : requiredNode(manifest, "layers", manifestUri)) {
            if (! slab.equals(requiredText(layer, "slab", manifestUri))) {
                continue;
            }

            final String layerName = requiredText(layer, "layer", manifestUri);
            final int layerZ0 = requiredInt(layer, "layer_z_0based", manifestUri);
            final double z = stackMinZ + layerZ0;
            checkRenderZ(layer, z, layerName, manifestUri);

            // derive the location from the base uri (rather than using the manifest's absolute transforms_json)
            // so that a copy of the fixes in another location works the same way
            final String transformsUri = baseUri + "/" + layerName + "/transforms.json";
            final LayerFix layerFix = loadLayerFix(transformsUri, layerName, slab, layerZ0);

            if (zToLayerFix.put(z, layerFix) != null) {
                throw new IllegalArgumentException(
                        manifestUri + " lists more than one layer for slab " + slab + " z " + z);
            }
        }

        LOG.info("load: found {} stitch fix layer(s) for slab {} in {}", zToLayerFix.size(), slab, manifestUri);

        return new SofimaStitchFix(slab, zToLayerFix);
    }

    /** @return true if the layer with the specified z has a stitch fix. */
    public boolean hasFixForZ(final Double z) {
        return zToLayerFix.containsKey(z);
    }

    /**
     * Checks that every fixed layer is a layer of the stack, so a mismatch fails before any stack is touched.
     *
     * @throws IllegalArgumentException
     *   if a fixed layer's z is not one of the specified stack z values.
     */
    public void validateZValues(final Collection<Double> stackZValues)
            throws IllegalArgumentException {
        final Set<Double> missingZValues = new HashSet<>(zToLayerFix.keySet());
        stackZValues.forEach(missingZValues::remove);
        if (! missingZValues.isEmpty()) {
            throw new IllegalArgumentException(
                    "stitch fix layer z values " + missingZValues + " for slab " + slab +
                    " are not in the stack");
        }
    }

    /**
     * Replaces the fixed transform of every tile in the specified layer.
     * All tiles are checked before any is changed.
     *
     * @throws IllegalArgumentException
     *   if the layer has no fix, a tile has no replacement, a replacement has no tile, or a tile's
     *   transform list does not hold the expected transforms.
     */
    public void apply(final Double z,
                      final ResolvedTileSpecCollection tileSpecs)
            throws IllegalArgumentException {

        final LayerFix layerFix = zToLayerFix.get(z);
        if (layerFix == null) {
            throw new IllegalArgumentException("slab " + slab + " has no stitch fix for z " + z);
        }

        // match tiles to mapping entries first, so that a bad layer is rejected before any tile is changed
        final Map<TileSpec, List<TransformSpec>> tileToSpecs = new HashMap<>();
        final List<String> problems = new ArrayList<>();
        final Set<String> unusedImageUrls = new HashSet<>(layerFix.imageUrlToSpecs().keySet());
        for (final TileSpec tileSpec : tileSpecs.getTileSpecs()) {
            final String imageUrl = tileSpec.getTileImageUrl();
            final List<TransformSpec> replacementSpecs = layerFix.imageUrlToSpecs().get(imageUrl);
            if (replacementSpecs == null) {
                problems.add("tile " + tileSpec.getTileId() + " (" + imageUrl + ") has no replacement");
                continue;
            }
            unusedImageUrls.remove(imageUrl);

            final String transformProblem = findTransformProblem(tileSpec, layerFix);
            if (transformProblem != null) {
                problems.add(transformProblem);
                continue;
            }
            tileToSpecs.put(tileSpec, replacementSpecs);
        }
        unusedImageUrls.forEach(imageUrl -> problems.add("replacement for " + imageUrl + " matches no tile"));

        if (! problems.isEmpty()) {
            throw new IllegalArgumentException(
                    "cannot apply stitch fix " + layerFix.layerName() + " to z " + z + ", found " + problems.size() +
                    " problem(s), the first are: " + problems.subList(0, Math.min(5, problems.size())));
        }

        tileToSpecs.forEach((tileSpec, replacementSpecs) -> replaceTransform(tileSpec,
                                                                             layerFix.replacedIndex(),
                                                                             replacementSpecs));

        LOG.info("apply: replaced transform {} of {} tiles in z {} with stitch fix {}",
                 layerFix.replacedIndex(), tileToSpecs.size(), z, layerFix.layerName());
    }

    /** @return a description of why the tile's transforms can't take the fix, or null if they can. */
    private static String findTransformProblem(final TileSpec tileSpec,
                                               final LayerFix layerFix) {
        final ListTransformSpec transforms = tileSpec.getTransforms();
        final int index = layerFix.replacedIndex();
        if ((transforms == null) || (transforms.size() <= index)) {
            return "tile " + tileSpec.getTileId() + " has fewer than " + (index + 1) + " transforms";
        }
        if (isNotA(transforms.getSpec(index), layerFix.replacedClassName())) {
            return "tile " + tileSpec.getTileId() + " transform " + index + " is not a " +
                   layerFix.replacedClassName();
        }
        if ((layerFix.precedingClassName() != null) &&
            ((index == 0) || isNotA(transforms.getSpec(index - 1), layerFix.precedingClassName()))) {
            return "tile " + tileSpec.getTileId() + " transform " + (index - 1) + " is not a " +
                   layerFix.precedingClassName();
        }
        return null;
    }

    /** @return true unless the spec is a leaf for the specified transform class. */
    private static boolean isNotA(final TransformSpec spec,
                                  final String className) {
        return ! ((spec instanceof LeafTransformSpec) && className.equals(((LeafTransformSpec) spec).getClassName()));
    }

    private static void replaceTransform(final TileSpec tileSpec,
                                         final int index,
                                         final List<TransformSpec> replacementSpecs) {
        final ListTransformSpec transforms = tileSpec.getTransforms();
        final List<TransformSpec> specs = transforms.toUtilList();
        final ListTransformSpec fixedTransforms = new ListTransformSpec(transforms.getId(), transforms.getMetaData());
        fixedTransforms.addAllSpecs(specs.subList(0, index));
        fixedTransforms.addAllSpecs(replacementSpecs);
        fixedTransforms.addAllSpecs(specs.subList(index + 1, specs.size()));
        tileSpec.setTransforms(fixedTransforms);
    }

    private static LayerFix loadLayerFix(final String transformsUri,
                                         final String layerName,
                                         final String slab,
                                         final int layerZ0)
            throws IllegalArgumentException {

        final JsonNode layerJson = readJson(transformsUri);

        // the per-layer file repeats the manifest's identifying values, so check that they agree
        final String fileSlab = requiredText(layerJson, "slab", transformsUri);
        final int fileLayerZ0 = requiredInt(layerJson, "layer_z_0based", transformsUri);
        if ((! slab.equals(fileSlab)) || (layerZ0 != fileLayerZ0)) {
            throw new IllegalArgumentException(
                    transformsUri + " is for slab " + fileSlab + " layer_z_0based " + fileLayerZ0 +
                    " but the manifest lists it for slab " + slab + " layer_z_0based " + layerZ0);
        }

        final int replacedIndex = requiredInt(layerJson, "replaces_transform_index", transformsUri);
        final String replacedClassName = requiredText(layerJson, "replaces_transform_class", transformsUri);
        final JsonNode precedingNode = layerJson.get("keep_preceding_transform");
        final String precedingClassName = (precedingNode == null) || precedingNode.isNull() ?
                                          null : precedingNode.asText();

        final Map<String, List<TransformSpec>> imageUrlToSpecs = new HashMap<>();
        final JsonNode tiles = requiredNode(layerJson, "tiles", transformsUri);
        for (final Iterator<Map.Entry<String, JsonNode>> it = tiles.fields(); it.hasNext(); ) {
            final Map.Entry<String, JsonNode> entry = it.next();
            final JsonNode specList = requiredNode(entry.getValue(), "specList", transformsUri);
            try {
                final TransformSpec[] specs = JsonUtils.MAPPER.treeToValue(specList, TransformSpec[].class);
                imageUrlToSpecs.put(entry.getKey(), Arrays.asList(specs));
            } catch (final IOException e) {
                throw new IllegalArgumentException(
                        "failed to parse specList for " + entry.getKey() + " in " + transformsUri, e);
            }
        }

        final JsonNode numTiles = layerJson.get("num_tiles");
        if ((numTiles != null) && (numTiles.asInt() != imageUrlToSpecs.size())) {
            throw new IllegalArgumentException(
                    transformsUri + " has num_tiles " + numTiles.asInt() + " but maps " +
                    imageUrlToSpecs.size() + " tiles");
        }

        LOG.info("loadLayerFix: loaded {} tile replacement(s) from {}", imageUrlToSpecs.size(), transformsUri);

        return new LayerFix(layerName, replacedIndex, replacedClassName, precedingClassName, imageUrlToSpecs);
    }

    /**
     * Cross-checks the derived z against the manifest's render_z_1based (if present), which assumes a stack
     * starting at z 1. A mismatch means the stack does not start where the fix producer assumed.
     */
    private static void checkRenderZ(final JsonNode layer,
                                     final double z,
                                     final String layerName,
                                     final String manifestUri) {
        final JsonNode renderZ = layer.get("render_z_1based");
        if ((renderZ != null) && (renderZ.asDouble() != z)) {
            throw new IllegalArgumentException(
                    manifestUri + " lists render_z_1based " + renderZ.asDouble() + " for " + layerName +
                    " but layer_z_0based plus the stack's minZ gives z " + z);
        }
    }

    private static JsonNode requiredNode(final JsonNode parent,
                                         final String name,
                                         final String sourceUri) {
        final JsonNode node = parent.get(name);
        if ((node == null) || node.isNull()) {
            throw new IllegalArgumentException("missing '" + name + "' in " + sourceUri);
        }
        return node;
    }

    private static String requiredText(final JsonNode parent,
                                       final String name,
                                       final String sourceUri) {
        return requiredNode(parent, name, sourceUri).asText();
    }

    private static int requiredInt(final JsonNode parent,
                                   final String name,
                                   final String sourceUri) {
        final JsonNode node = requiredNode(parent, name, sourceUri);
        if (! node.canConvertToInt()) {
            throw new IllegalArgumentException("'" + name + "' in " + sourceUri + " is not an integer");
        }
        return node.asInt();
    }

    /**
     * Reads JSON from a gs:// URI (anonymously, like {@link org.janelia.alignment.transform.DisplacementFieldTransform}
     * reads its fields), a file:// URI, or a plain local path.
     */
    private static JsonNode readJson(final String uri)
            throws IllegalArgumentException {
        try {
            final byte[] bytes;
            if (uri.startsWith("gs://")) {
                final Storage storage = StorageOptions.getUnauthenticatedInstance().getService();
                bytes = storage.readAllBytes(BlobId.fromGsUtilUri(uri));
            } else {
                final String path = uri.startsWith("file://") ? URI.create(uri).getPath() : uri;
                bytes = Files.readAllBytes(Paths.get(path));
            }
            return JsonUtils.MAPPER.readTree(bytes);
        } catch (final Exception e) {
            throw new IllegalArgumentException("failed to read " + uri, e);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(SofimaStitchFix.class);
}
