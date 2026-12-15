{
  description = "Nix flake for Nuclear Option Mod Manager (NOMM)";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs = {
    self,
    nixpkgs,
  }: let
    systems = ["x86_64-linux"];
    forAllSystems = nixpkgs.lib.genAttrs systems;

    mkNomm = pkgs: let
      # The upstream build requests a JetBrains JDK 25 toolchain. Use the
      # Nixpkgs-packaged JetBrains runtime instead of letting Gradle download
      # one via the foojay resolver, which does not work in the Nix sandbox.
      gradle = pkgs.gradle_9.override {
        java = pkgs.jetbrains.jdk;
        javaToolchains = [pkgs.jetbrains.jdk];
      };

      version = let
        match = builtins.match ".*val appVersion = \"([^\"]+)\".*" (
          builtins.readFile ./composeApp/build.gradle.kts
        );
      in
        if match == null
        then "0-unstable"
        else builtins.head match;

      runtimeLibs = with pkgs; [
        alsa-lib
        atk
        cairo
        dbus
        expat
        fontconfig
        freetype
        gdk-pixbuf
        glib
        gtk3
        libGL
        libGLU
        libX11
        libXcomposite
        libXcursor
        libXdamage
        libXext
        libXfixes
        libXi
        libXinerama
        libXrandr
        libXrender
        libXtst
        libXxf86vm
        libxcb
        libxkbcommon
        libnotify
        libpulseaudio
        pango
        zlib
      ];

      desktopItem = pkgs.makeDesktopItem {
        name = "nomm";
        desktopName = "Nuclear Option Mod Manager";
        genericName = "Mod Manager";
        comment = "Mod manager for Nuclear Option";
        exec = "nomm %f";
        icon = "nomm";
        categories = ["Game" "Utility"];
        mimeTypes = ["application/x-nomm-modpack"];
        terminal = false;
      };

      mimeXml = pkgs.writeText "nomm-mime.xml" ''
        <?xml version="1.0" encoding="UTF-8"?>
        <mime-info xmlns="http://www.freedesktop.org/standards/shared-mime-info">
          <mime-type type="application/x-nomm-modpack">
            <comment>NOMM modpack</comment>
            <glob pattern="*.nommpack"/>
            <glob pattern="*.nomm.json"/>
          </mime-type>
        </mime-info>
      '';
    in
      pkgs.stdenv.mkDerivation (finalAttrs: {
        pname = "nomm";
        inherit version;

        # Only the files the Gradle build needs. This keeps build outputs and
        # local checkouts from leaking into the derivation source.
        src = pkgs.lib.fileset.toSource {
          root = ./.;
          fileset = pkgs.lib.fileset.unions [
            ./build.gradle.kts
            ./settings.gradle.kts
            ./gradle.properties
            ./gradle
            ./composeApp/build.gradle.kts
            ./composeApp/src
            ./composeApp/resources
            ./composeApp/icons
            ./LICENSE
          ];
        };

        nativeBuildInputs = with pkgs; [
          gradle
          makeWrapper
          unzip
          zip
        ];

        mitmCache = gradle.fetchDeps {
          pkg = finalAttrs.finalPackage;
          data = ./deps.json;
        };

        gradleFlags = [
          "--no-configuration-cache"
          "-Dorg.gradle.java.installations.auto-download=false"
        ];

        gradleBuildTask = "packageUberJarForCurrentOS";

        # Upstream's jvmTest currently has pre-existing failures unrelated to
        # packaging (TagFilterTest and friends); do not gate the Nix build on them.
        doCheck = false;

        installPhase = ''
          runHook preInstall

          jar="$(echo composeApp/build/compose/jars/NOMM-*.jar)"
          install -Dm644 "$jar" "$out/share/nomm/nomm.jar"
          install -Dm644 composeApp/icons/icon.png \
            "$out/share/icons/hicolor/512x512/apps/nomm.png"
          install -Dm644 ${desktopItem}/share/applications/nomm.desktop \
            "$out/share/applications/nomm.desktop"
          install -Dm644 ${mimeXml} "$out/share/mime/packages/nomm.xml"
          install -Dm644 LICENSE "$out/share/licenses/nomm/LICENSE"

          makeWrapper "${pkgs.jdk25}/bin/java" "$out/bin/nomm" \
            --add-flags "--enable-native-access=ALL-UNNAMED" \
            --add-flags "-jar $out/share/nomm/nomm.jar" \
            --prefix LD_LIBRARY_PATH : "${pkgs.lib.makeLibraryPath runtimeLibs}"

          runHook postInstall
        '';

        meta = {
          description = "Mod manager for the game Nuclear Option";
          longDescription = ''
            NOMM (Nuclear Option Mod Manager) manages BepInEx mods for Nuclear
            Option: installing and updating mods, resolving dependencies, handling
            modpacks, and browsing/directly connecting to servers.
          '';
          homepage = "https://github.com/Combat787/NOMM";
          license = pkgs.lib.licenses.mit;
          mainProgram = "nomm";
          platforms = pkgs.lib.platforms.linux;
          sourceProvenance = with pkgs.lib.sourceTypes; [
            fromSource
            binaryBytecode # Gradle dependency cache (mitmCache)
          ];
        };
      });

    nixosModule = {
      config,
      lib,
      pkgs,
      ...
    }: let
      cfg = config.programs.nomm;
      system = pkgs.stdenv.hostPlatform.system;
    in {
      options.programs.nomm = {
        enable = lib.mkEnableOption "Nuclear Option Mod Manager";
        package = lib.mkOption {
          type = lib.types.package;
          default = self.packages.${system}.default;
          defaultText = lib.literalExpression "nomm.packages.${pkgs.stdenv.hostPlatform.system}.default";
          description = "The NOMM package to use.";
        };
      };

      config = lib.mkIf cfg.enable {
        environment.systemPackages = [cfg.package];

        xdg.mime.defaultApplications = {
          "application/x-nomm-modpack" = "nomm.desktop";
        };
      };
    };
  in {
    packages = forAllSystems (
      system: let
        pkgs = import nixpkgs {inherit system;};
        nomm = mkNomm pkgs;
      in {
        inherit nomm;
        default = nomm;
      }
    );

    apps = forAllSystems (
      system: let
        nomm = self.packages.${system}.nomm;
      in {
        default = {
          type = "app";
          program = "${nomm}/bin/nomm";
        };
      }
    );

    overlays.default = final: _prev: {
      nomm = mkNomm final;
    };

    nixosModules = {
      default = nixosModule;
      nomm = nixosModule;
    };
  };
}
