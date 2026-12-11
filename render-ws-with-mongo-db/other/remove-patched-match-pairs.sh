#!/bin/bash

set -e

# ----------------------------------------------------------------------------
# Removes the match pairs that PATCH_MFOV_MONTAGE_MATCHES added to a stack's match collection.
#
# The patch step saves its pairs into the same collection as the derived matches, so the only
# way to tell them apart is by weight: derived matches have weight 1.0, while patched pairs use
# the reduced patch weights (e.g. startPositionMatchWeight 0.001, resinMfovStartPositionMatchWeight
# 0.0001, and crossMfovStartPositionMatchWeight 0.00001).  A pair is treated as patched when it
# has at least one match and all of its match weights are less than 1.
#
# The pairs are removed directly in MongoDB with one deleteMany because the render web service
# has no weight based delete and removing the pairs one at a time would take far too long.
#
# The match collection is <stack>_match unless --collection is specified.

DB_URI="mongodb://localhost:27017/match"
OWNER="hess_wafers_60_61"

# ----------------------------------------------------------------------------
# Parse named parameters

ARG_STACK=""
ARG_COLLECTION=""
ARG_SKIP_CONFIRM="false"

usage() {
  echo "
USAGE $0 --stack <stack> [--owner <owner>] [--skip-confirm]
      $0 --collection <match collection> [--owner <owner>] [--skip-confirm]

  --stack         stack whose <stack>_match collection should have its patched pairs removed
                  (e.g. w61_s070_r00_gc_bc_par)
  --collection    match collection to remove patched pairs from (instead of --stack)
  --owner         match collection owner (default: ${OWNER})
  --skip-confirm  remove the pairs without asking first

Example:
  $0 --stack w61_s070_r00_gc_bc_par
"
  exit 1
}

if (( $# < 1 )); then
  usage
fi

while [[ $# -gt 0 ]]; do
  case "${1}" in
    --stack)
      ARG_STACK="${2:?'--stack requires a value'}"
      shift 2
      ;;
    --collection)
      ARG_COLLECTION="${2:?'--collection requires a value'}"
      shift 2
      ;;
    --owner)
      OWNER="${2:?'--owner requires a value'}"
      shift 2
      ;;
    --skip-confirm)
      ARG_SKIP_CONFIRM="true"
      shift
      ;;
    -h|--help)
      usage
      ;;
    *)
      echo "ERROR: unrecognized parameter '${1}'"
      usage
      ;;
  esac
done

# ----------------------------------------------------------------------------
# Validate parameters and derive the collection names

if [ -n "${ARG_STACK}" ] && [ -n "${ARG_COLLECTION}" ]; then
  echo "ERROR: specify either --stack or --collection, not both"
  usage
elif [ -n "${ARG_STACK}" ]; then
  MATCH_COLLECTION="${ARG_STACK}_match"
elif [ -n "${ARG_COLLECTION}" ]; then
  MATCH_COLLECTION="${ARG_COLLECTION}"
else
  echo "ERROR: --stack or --collection is required"
  usage
fi

# render only allows alphanumeric names with single underscores, which also keeps the
# names safe to embed in the mongosh javascript below
NAME_PATTERN='^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$'
for NAME in "${OWNER}" "${MATCH_COLLECTION}"; do
  if [[ ! "${NAME}" =~ ${NAME_PATTERN} ]]; then
    echo "ERROR: '${NAME}' is not a valid render owner or match collection name"
    exit 1
  fi
done

# render stores match collections in the match database as <owner>__<collection>
DB_COLLECTION="${OWNER}__${MATCH_COLLECTION}"

# pairs with at least one match whose weights are all less than 1
PATCHED_FILTER='{ "matches.w.0": { $exists: true }, "matches.w": { $not: { $elemMatch: { $gte: 1 } } } }'

run_mongosh() {
  mongosh "${DB_URI}" --quiet --eval "${1}"
}

# ----------------------------------------------------------------------------
# Summarize what would be removed

COLLECTION_EXISTS=$(run_mongosh "print(db.getCollectionNames().includes('${DB_COLLECTION}'))")
if [ "${COLLECTION_EXISTS}" != "true" ]; then
  echo "ERROR: match collection ${OWNER} :: ${MATCH_COLLECTION} (${DB_COLLECTION}) does not exist"
  exit 1
fi

echo "
Removing patched match pairs from:
  owner:            ${OWNER}
  match collection: ${MATCH_COLLECTION}
  mongo collection: match.${DB_COLLECTION}
"

# counts all and patched pairs, and breaks the patched pairs down by weight and by whether
# they are same layer (pGroupId == qGroupId) or cross layer pairs
SUMMARY_JS="
const c = db.getCollection('${DB_COLLECTION}');
const patched = ${PATCHED_FILTER};
print('total pairs:   ' + c.countDocuments({}));
print('patched pairs: ' + c.countDocuments(patched));
print('');
print('patched pairs by first match weight and layer type:');
c.aggregate([
  { \$match: patched },
  { \$group: { _id: { weight: { \$arrayElemAt: [ '\$matches.w', 0 ] },
                      sameLayer: { \$eq: [ '\$pGroupId', '\$qGroupId' ] } },
               pairs: { \$sum: 1 } } },
  { \$sort: { '_id.weight': -1, '_id.sameLayer': -1 } }
]).forEach(r => print('  weight ' + r._id.weight + ', ' +
                      (r._id.sameLayer ? 'same layer' : 'cross layer') + ': ' + r.pairs + ' pairs'));
"

run_mongosh "${SUMMARY_JS}"

PATCHED_COUNT=$(run_mongosh "print(db.getCollection('${DB_COLLECTION}').countDocuments(${PATCHED_FILTER}))")

if [ "${PATCHED_COUNT}" = "0" ]; then
  printf "\nnothing to remove\n\n"
  exit 0
fi

# ----------------------------------------------------------------------------
# Confirm and remove

if [ "${ARG_SKIP_CONFIRM}" = "true" ]; then
  printf "\n--skip-confirm was specified, so not asking before removing them\n"
else
  echo
  read -r -p "Do you want to remove the ${PATCHED_COUNT} patched pairs? (y/n) "
  if [[ ! $REPLY =~ ^[Yy]$ ]]; then
    printf "\nnothing was removed\n\n"
    exit 0
  fi
fi

REMOVE_JS="
const c = db.getCollection('${DB_COLLECTION}');
const result = c.deleteMany(${PATCHED_FILTER});
print('removed ' + result.deletedCount + ' patched pairs, ' + c.countDocuments({}) + ' pairs remain');
"

echo
run_mongosh "${REMOVE_JS}"
echo
