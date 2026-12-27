// swift-tools-version: 6.0

import PackageDescription

let package = Package(
    name: "PiRoam",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "PiRoam", targets: ["PiRoam"]),
    ],
    targets: [
        .binaryTarget(name: "PiRoamTsnet", path: "Frameworks/PiRoamTsnet.xcframework"),
        .target(
            name: "PiRoam",
            dependencies: ["PiRoamTsnet"],
            exclude: ["Assets.xcassets"]
        ),
    ]
)
