package com.kerneldroid.karchiver.data.elevation;

// One independent enumeration. A short page ends the listing, null signals failure.
interface IDirectoryCursor {
    List<String> nextPage();
}
