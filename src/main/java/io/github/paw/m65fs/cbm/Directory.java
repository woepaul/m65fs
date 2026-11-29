package io.github.paw.m65fs.cbm;

/**
 * A directory: the whole disk, or (D81) a subdirectory in a partition. Both have a header sector
 * on their first track (name, ID) and a chain of directory sectors.
 *
 * @param header the header sector (18/0, 40/0, or sector 0 of a subdirectory's first track)
 * @param firstSector where its directory chain starts
 */
public record Directory(TrackSector header, TrackSector firstSector) {}
