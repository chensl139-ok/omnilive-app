// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "OmniLiveCore",
    platforms: [.macOS(.v13), .iOS(.v16)],
    products: [
        .library(name: "OmniLiveCore", targets: ["OmniLiveCore"])
    ],
    targets: [
        .target(
            name: "OmniLiveCore",
            path: "Sources/Core"
        ),
        .executableTarget(
            name: "OmniLiveCoreVerify",
            dependencies: ["OmniLiveCore"],
            path: "Tests/OmniLiveCoreVerify"
        )
    ]
)
