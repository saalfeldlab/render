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

import mpicbg.trakem2.transform.AffineModel2D;

import org.janelia.alignment.json.JsonUtils;
import org.janelia.alignment.spec.LeafTransformSpec;
import org.janelia.alignment.spec.ListTransformSpec;
import org.janelia.alignment.spec.ResolvedTileSpecCollection;
import org.janelia.alignment.spec.TileSpec;
import org.janelia.alignment.spec.TransformSpec;
import org.janelia.alignment.transform.DisplacementFieldTransform;
import org.janelia.alignment.transform.StageCreepCorrectionTransform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The SOFIMA stitch fixes for one slab: restitched layers whose tiles get a replacement for one transform in their
 * transform list. For multi-SEM, a tile's transforms are {@code [ExponentialFunctionOffsetTransform,
 * AffineModel2D]}, or in early layers {@code [ExponentialFunctionOffsetTransform, StageCreepCorrectionTransform,
 * AffineModel2D]}. Everything after the first transform is replaced by a tile-local
 * {@code DisplacementFieldTransform} followed by a translation. The stage creep correction goes too, because the
 * SOFIMA restitching worked on tiles with only the first transform applied, so its field already accounts for creep.
 * <p>
 * The fixes live under a base URI holding a {@code manifest.json} that lists every fixed layer as
 * {@code { "layer": "w61_s077_r00_layer10", "slab": "w61_s077_r00", "layer_z_0based": 10, "render_z_1based": 11 }},
 * and one {@code <layer>/transforms.json} per layer that maps each tile's mipmap level 0 image URL to the
 * replacement spec list.
 * <p>
 * A layer's z is derived like the SOFIMA field's z-slice index: {@code layer_z_0based} counts from the stack's
 * {@code minZ}. Everything about a fix is checked before it is applied (layer z, each tile's transform layout, and a
 * one-to-one match of tiles and mapping entries), so a mismatch fails the import rather than leaving a partly
 * fixed layer.
 * <p>
 * The layout is checked by class rather than with the {@code replaces_transform_index} in transforms.json, since
 * that index assumes there is no stage creep correction transform.
 */
public class SofimaStitchFix {

    /**
     * Replacement spec lists for one layer, keyed by tile image URL, plus the classes of the transform that is kept
     * (the tile's first) and of the transform that must be its last (replaced along with any creep correction).
     */
    private record LayerFix(String layerName,
                            String replacedClassName,
                            String firstClassName,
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
            // the replacement exists, so failing to remove it means an earlier tile with the same image used it
            if (! unusedImageUrls.remove(imageUrl)) {
                problems.add("tile " + tileSpec.getTileId() + " has the same image as another tile (" + imageUrl +
                             "), so the replacement for it matches more than one tile");
                continue;
            }

            // getResolvedTiles resolves references but does not flatten them, so flatten first for the layout
            // check (and the replacement) to see the effective leaf transforms.  Changing the tile here is safe even
            // if the layer is rejected below, because a rejected layer fails the import before anything is saved.
            try {
                if (tileSpec.getTransforms() != null) {
                    tileSpec.flattenTransforms();
                }
            } catch (final IllegalStateException e) {
                problems.add("tile " + tileSpec.getTileId() + " transforms cannot be flattened: " + e.getMessage());
                continue;
            }

            if (! hasExpectedLayout(tileSpec.getTransforms(), layerFix)) {
                problems.add("tile " + tileSpec.getTileId() + " transforms " + describe(tileSpec.getTransforms()) +
                             " are not [" + layerFix.firstClassName() + ", (" + STAGE_CREEP_CLASS_NAME + ")*, " +
                             layerFix.replacedClassName() + "]");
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

        // count the tiles that lose a creep correction, so the log shows how many had one
        int creepCorrectedTileCount = 0;
        for (final Map.Entry<TileSpec, List<TransformSpec>> entry : tileToSpecs.entrySet()) {
            final TileSpec tileSpec = entry.getKey();
            if (tileSpec.getTransforms().size() > 2) {
                creepCorrectedTileCount++;
            }
            replaceAllButFirstTransform(tileSpec, entry.getValue());
        }

        LOG.info("apply: replaced all but the first transform of {} tiles ({} with stage creep correction) " +
                 "in z {} with stitch fix {}",
                 tileToSpecs.size(), creepCorrectedTileCount, z, layerFix.layerName());
    }

    /**
     * @return true if the transforms are the kept first transform, any number of stage creep corrections, and the
     *         replaced transform last.
     */
    private static boolean hasExpectedLayout(final ListTransformSpec transforms,
                                             final LayerFix layerFix) {
        if ((transforms == null) || (transforms.size() < 2)) {
            return false;
        }
        final int lastIndex = transforms.size() - 1;
        if (isNotA(transforms.getSpec(0), layerFix.firstClassName()) ||
            isNotA(transforms.getSpec(lastIndex), layerFix.replacedClassName())) {
            return false;
        }
        for (int i = 1; i < lastIndex; i++) {
            if (isNotA(transforms.getSpec(i), STAGE_CREEP_CLASS_NAME)) {
                return false;
            }
        }
        return true;
    }

    /** @return the class names of the transforms (or kind of spec for a non-leaf), e.g. for error messages. */
    private static String describe(final ListTransformSpec transforms) {
        if (transforms == null) {
            return "[]";
        }
        return transforms.toUtilList().stream()
                .map(spec -> (spec instanceof LeafTransformSpec) ?
                             ((LeafTransformSpec) spec).getClassName() : spec.getClass().getSimpleName())
                .toList()
                .toString();
    }

    /** @return true unless the spec is a leaf for the specified transform class. */
    private static boolean isNotA(final TransformSpec spec,
                                  final String className) {
        return ! ((spec instanceof LeafTransformSpec) && className.equals(((LeafTransformSpec) spec).getClassName()));
    }

    private static void replaceAllButFirstTransform(final TileSpec tileSpec,
                                                    final List<TransformSpec> replacementSpecs) {
        final ListTransformSpec transforms = tileSpec.getTransforms();
        final ListTransformSpec fixedTransforms = new ListTransformSpec(transforms.getId(), transforms.getMetaData());
        fixedTransforms.addSpec(transforms.getSpec(0));
        fixedTransforms.addAllSpecs(replacementSpecs);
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

        // replaces_transform_index is not used (see class comment), and keep_preceding_transform names the kept
        // first transform, which is right before the replaced one only for tiles without creep correction
        final String replacedClassName = requiredText(layerJson, "replaces_transform_class", transformsUri);
        final String firstClassName = requiredText(layerJson, "keep_preceding_transform", transformsUri);

        final Map<String, List<TransformSpec>> imageUrlToSpecs = new HashMap<>();
        final JsonNode tiles = requiredNode(layerJson, "tiles", transformsUri);
        for (final Iterator<Map.Entry<String, JsonNode>> it = tiles.fields(); it.hasNext(); ) {
            final Map.Entry<String, JsonNode> entry = it.next();
            final JsonNode specList = requiredNode(entry.getValue(), "specList", transformsUri);
            final TransformSpec[] specs;
            try {
                specs = JsonUtils.MAPPER.treeToValue(specList, TransformSpec[].class);
            } catch (final IOException e) {
                throw new IllegalArgumentException(
                        "failed to parse specList for " + entry.getKey() + " in " + transformsUri, e);
            }
            // the replacement removes the tile's affine (and any creep correction), so anything other than the
            // stitch fix field plus its placing affine (e.g. an empty list) would leave the tile misplaced
            if ((specs == null) || (specs.length != 2) ||
                isNotA(specs[0], DISPLACEMENT_FIELD_CLASS_NAME) || isNotA(specs[1], AFFINE_CLASS_NAME)) {
                throw new IllegalArgumentException(
                        "specList for " + entry.getKey() + " in " + transformsUri + " is not [" +
                        DISPLACEMENT_FIELD_CLASS_NAME + ", " + AFFINE_CLASS_NAME + "]");
            }
            imageUrlToSpecs.put(entry.getKey(), Arrays.asList(specs));
        }

        final JsonNode numTiles = layerJson.get("num_tiles");
        if ((numTiles != null) && (numTiles.asInt() != imageUrlToSpecs.size())) {
            throw new IllegalArgumentException(
                    transformsUri + " has num_tiles " + numTiles.asInt() + " but maps " +
                    imageUrlToSpecs.size() + " tiles");
        }

        LOG.info("loadLayerFix: loaded {} tile replacement(s) from {}", imageUrlToSpecs.size(), transformsUri);

        return new LayerFix(layerName, replacedClassName, firstClassName, imageUrlToSpecs);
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

    /** Stage creep correction is replaced along with the affine, since the restitching did not apply it. */
    private static final String STAGE_CREEP_CLASS_NAME = StageCreepCorrectionTransform.class.getName();

    /** Classes of the two replacement specs: the tile-local stitch fix field and the affine that places it. */
    private static final String DISPLACEMENT_FIELD_CLASS_NAME = DisplacementFieldTransform.class.getName();
    private static final String AFFINE_CLASS_NAME = AffineModel2D.class.getName();

    private static final Logger LOG = LoggerFactory.getLogger(SofimaStitchFix.class);
}
