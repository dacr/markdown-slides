{
  description = "markdown-slides - presentations written in markdown, listed, searched, played and shared";

  inputs = {
    nixstable.url   = "github:NixOS/nixpkgs/nixos-26.05";
    nixunstable.url = "github:nixos/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { self, nixstable, nixunstable, flake-utils }:
    (flake-utils.lib.eachDefaultSystem (system:
    let
      stable = import nixstable {
        inherit system;
        config.allowUnfree = true;
      };
      unstable = import nixunstable {
        inherit system;
        config.allowUnfree = true;
      };
      lib = stable.lib;

      # Lucene 10 needs java 21+, the build uses the JDK found in the environment (mill-jvm-version: system)
      jdk = stable.jdk25;

      mill = unstable.mill.override {
        jre = jdk;
      };
      scl = unstable.scala-cli.override {
        jre = jdk;
      };

      # The headless browser drawing the thumbnails and printing the PDF exports, kept apart from the libraries of the
      # session (LD_LIBRARY_PATH) : built for another glibc, they prevent it from starting
      chromium = stable.writeShellScriptBin "chromium" ''
        exec env -u LD_LIBRARY_PATH ${stable.chromium}/bin/chromium "$@"
      '';

      # The jar needs these JVM options (see build.mill)
      jvmOptions = [
        "--enable-native-access=ALL-UNNAMED"
        "--add-modules" "jdk.incubator.vector"
        "--add-opens" "java.base/java.nio=ALL-UNNAMED"
        "--add-opens" "java.base/sun.nio.ch=ALL-UNNAMED"
      ];

      version = "0.1.0-${self.shortRev or self.dirtyShortRev or "dirty"}";

      # Only what the build reads : a change of the documentation or of the examples rebuilds nothing
      src = lib.fileset.toSource {
        root = ./.;
        fileset = lib.fileset.unions [ ./build.mill ./src ];
      };

      millEnv = ''
        export HOME=$TMPDIR
        export JAVA_HOME=${jdk.home}
        export MILL_OUTPUT_DIR=$TMPDIR/out
      '';

      # Every library of the build, the compiler bridge included, fetched once with a fixed hash (coursier cache).
      # Its name holds the hash of build.mill : a changed dependency cannot be hidden by the cache of the store.
      # The hash to set after a dependency change : `nix build .#deps` prints it.
      deps = stable.stdenvNoCC.mkDerivation {
        name = "markdown-slides-deps-${builtins.substring 0 12 (builtins.hashFile "sha256" ./build.mill)}";
        inherit src;
        nativeBuildInputs = [ mill jdk ];
        buildPhase = ''
          ${millEnv}
          export COURSIER_CACHE=$out
          mill --no-server --ticker false __.prepareOffline
          # the compiler bridge is only fetched by a compilation
          mill --no-server --ticker false compile
        '';
        installPhase = ''
          # coursier's own bookkeeping, written with dates
          find $out -name '*.lock' -o -name '.*.checked' -o -name '*.lastUpdated' -o -name '.links' | xargs rm -rf
        '';
        dontFixup = true;
        outputHashMode = "recursive";
        outputHashAlgo = "sha256";
        outputHash = "sha256-AfyalWH1qSHcTqhE/QCujaJGRZBRXmY+Og44C4r5TCs=";
      };

      package = stable.stdenvNoCC.mkDerivation {
        pname = "markdown-slides";
        inherit version src;
        nativeBuildInputs = [ mill jdk stable.makeWrapper ];
        buildPhase = ''
          ${millEnv}
          cp -r ${deps} $TMPDIR/coursier
          chmod -R u+w $TMPDIR/coursier
          export COURSIER_CACHE=$TMPDIR/coursier
          mill --no-server --ticker false --offline assembly
        '';
        installPhase = ''
          install -Dm644 $MILL_OUTPUT_DIR/assembly.dest/out.jar $out/share/markdown-slides/markdown-slides.jar
          makeWrapper ${jdk}/bin/java $out/bin/markdown-slides \
            --add-flags "${lib.concatStringsSep " " jvmOptions}" \
            --add-flags "\$MARKDOWN_SLIDES_JAVA_OPTS" \
            --add-flags "-jar $out/share/markdown-slides/markdown-slides.jar"
        '';
        meta.mainProgram = "markdown-slides";
      };
    in
    {
      packages.default = package;
      packages.deps = deps;

      devShells.default = stable.mkShell {
        packages = [
          unstable.opencode      # The AI Agents
          unstable.claude-code

          # Scala development
          jdk                    # Java runtime
          mill                   # Build tool, keep build.mill mill-version in line (make check-mill)
          scl                    # Scripting
          stable.scalafmt        # Formatter

          # Makefile operations
          stable.gnumake
          stable.curl
          stable.jq
          stable.git
          stable.xdg-utils       # xdg-open (make open)

          # Troubleshooting
          stable.lmdb.bin        # mdb_stat, mdb_dump : inspect the database (~/.markdown-slides/database)
          stable.poppler-utils   # pdfinfo, pdftotext : check a PDF export, its bookmarks and text
          stable.imagemagick     # identify / convert : check a thumbnail
        ] ++ lib.optionals stable.stdenv.isLinux [
          chromium               # Application runtime : thumbnails and PDF exports
        ];

        shellHook = ''
          # the browser of the flake, unless another one was chosen (.envrc.local)
          ${lib.optionalString stable.stdenv.isLinux ''export MARKDOWN_SLIDES_BROWSER="''${MARKDOWN_SLIDES_BROWSER:-chromium}"''}
          echo "🎞️ markdown-slides dev environment loaded - make help"
        '';
      };
    }
  ))
  // {
    # ---------------------------------------------------------------------------------------------------------------------
    # nixos service integration, system independent
    nixosModules.default = { config, pkgs, lib, ... }:
    let
      cfg = config.services.markdown-slides;
    in {
      options.services.markdown-slides = {
        enable = lib.mkEnableOption "markdown-slides";
        package = lib.mkOption {
          type = lib.types.package;
          description = "The markdown-slides package to run";
          default = self.packages.${pkgs.stdenv.hostPlatform.system}.default;
        };
        user = lib.mkOption {
          type = lib.types.str;
          description = "User running the service, it must be able to read the presentation directories";
        };
        group = lib.mkOption {
          type = lib.types.nullOr lib.types.str;
          description = "Group of the service, the user's primary group when null";
          default = null;
        };
        host = lib.mkOption {
          type = lib.types.str;
          description = "Listening network interface - 0.0.0.0 for participants to follow from their own devices";
          default = "127.0.0.1";
        };
        port = lib.mkOption {
          type = lib.types.port;
          description = "Listening port";
          default = 8048;
        };
        openFirewall = lib.mkOption {
          type = lib.types.bool;
          description = "Open the listening port in the firewall, for the other devices of the network";
          default = false;
        };
        dataDirectory = lib.mkOption {
          type = lib.types.str;
          description = "Database (LMDB), thumbnails and PDF exports";
          default = "/var/lib/markdown-slides";
        };
        sources = lib.mkOption {
          type = lib.types.listOf lib.types.str;
          description = "The presentation directories, git working trees or not";
        };
        themeDirectories = lib.mkOption {
          type = lib.types.listOf lib.types.str;
          description = "reveal.js themes (css files), besides the built-in ones";
          default = [ ];
        };
        defaultTheme = lib.mkOption {
          type = lib.types.str;
          description = "The theme used until another one is chosen from the user interface";
          default = "orange-white";
        };
        browser = lib.mkOption {
          type = lib.types.nullOr lib.types.str;
          description = "Headless browser drawing the thumbnails and printing the PDF exports; null : the user interface draws the thumbnails, no PDF export";
          default = lib.getExe pkgs.chromium;
          defaultText = lib.literalExpression "lib.getExe pkgs.chromium";
        };
        pdfAuthor = lib.mkOption {
          type = lib.types.str;
          description = "Author written in the PDF exports";
          default = "";
        };
        embeddings = {
          baseUrl = lib.mkOption {
            type = lib.types.str;
            description = "Any OpenAI compatible embeddings server, for the search by meaning";
            default = "http://127.0.0.1:8081";
          };
          model = lib.mkOption {
            type = lib.types.str;
            description = "Embeddings model; empty : search by words only";
            default = "qwen3-embedding-4b";
          };
        };
        vision = {
          baseUrl = lib.mkOption {
            type = lib.types.str;
            description = "Any OpenAI compatible chat completions server with a vision model, reading the text of the pictures of the slides";
            default = "http://127.0.0.1:8081";
          };
          model = lib.mkOption {
            type = lib.types.str;
            description = "Vision model; empty : the pictures are not read";
            default = "local-vision-chat";
          };
        };
        environmentFile = lib.mkOption {
          type = lib.types.nullOr lib.types.str;
          description = "File of secrets (MARKDOWN_SLIDES_EMBEDDINGS_API_KEY, MARKDOWN_SLIDES_EMBEDDINGS_PASSWORD...), kept out of the store";
          default = null;
        };
        javaOptions = lib.mkOption {
          type = lib.types.str;
          description = "JVM options, besides the ones the application needs";
          default = "-Xms128m -Xmx2g";
        };
      };

      config = lib.mkIf cfg.enable {
        networking.firewall.allowedTCPPorts = lib.optional cfg.openFirewall cfg.port;
        systemd.tmpfiles.rules = [
          "d ${cfg.dataDirectory} 0700 ${cfg.user} - -"
        ];
        systemd.services.markdown-slides = {
          description = "markdown-slides presentations service";
          after = [ "network-online.target" ];
          wants = [ "network-online.target" ];
          wantedBy = [ "multi-user.target" ];
          environment = {
            MARKDOWN_SLIDES_LISTEN_HOST         = cfg.host;
            MARKDOWN_SLIDES_LISTEN_PORT         = toString cfg.port;
            MARKDOWN_SLIDES_DATA_DIRECTORY      = cfg.dataDirectory;
            MARKDOWN_SLIDES_SOURCES             = lib.concatStringsSep "," cfg.sources;
            MARKDOWN_SLIDES_THEME_DIRECTORIES   = lib.concatStringsSep "," cfg.themeDirectories;
            MARKDOWN_SLIDES_DEFAULT_THEME       = cfg.defaultTheme;
            MARKDOWN_SLIDES_BROWSER             = if cfg.browser == null then "" else cfg.browser;
            MARKDOWN_SLIDES_PDF_AUTHOR          = cfg.pdfAuthor;
            MARKDOWN_SLIDES_EMBEDDINGS_BASE_URL = cfg.embeddings.baseUrl;
            MARKDOWN_SLIDES_EMBEDDINGS_MODEL    = cfg.embeddings.model;
            MARKDOWN_SLIDES_VISION_BASE_URL     = cfg.vision.baseUrl;
            MARKDOWN_SLIDES_VISION_MODEL        = cfg.vision.model;
            MARKDOWN_SLIDES_JAVA_OPTS           = cfg.javaOptions;
          };
          serviceConfig = {
            ExecStart = lib.getExe cfg.package;
            User = cfg.user;
            Restart = "on-failure";
          } // lib.optionalAttrs (cfg.group != null) {
            Group = cfg.group;
          } // lib.optionalAttrs (cfg.environmentFile != null) {
            EnvironmentFile = cfg.environmentFile;
          };
        };
      };
    };
  };
}
