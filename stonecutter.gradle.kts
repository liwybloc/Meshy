plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.20.1-forge" /* [SC] DO NOT EDIT */

stonecutter parameters {
    val loader = current.project.substringAfterLast('-')
    constants {
        match(loader, "fabric", "neoforge", "forge", "quilt")
    }
}