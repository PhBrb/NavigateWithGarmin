import Toybox.Lang;

// The tile grid. The numbers are shared with the phone and tools/prepare_map.py, see docs/FORMATS.md.
module Shapes {
    const TILES_PER_DEGREE = 200;
    const TILE_METRES = 556.6;      // north to south; east to west it shrinks with the latitude
    const GRID = 255.0;
    const FINE = 8;                 // steps of a fine corner for each step of the grid
}
