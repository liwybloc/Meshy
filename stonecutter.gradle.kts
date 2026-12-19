plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "26.4-fabric" /* [SC] DO NOT EDIT */

stonecutter parameters {
    val loader = current.project.substringAfterLast('-')
    constants {
        match(loader, "fabric", "neoforge", "forge", "quilt")
    }
}
