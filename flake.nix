{
  description = "graph-guard development environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs =
    { nixpkgs, flake-utils, ... }:
    flake-utils.lib.eachDefaultSystem (
      system:
      let
        pkgs = nixpkgs.legacyPackages.${system};
      in
      {
        devShells.default = pkgs.mkShell {
          packages = with pkgs; [
            jdk21
            nodejs_24
            (python3.withPackages (ps: [ ps.mkdocs-material ]))
            uv
            asciinema
            asciinema-agg
          ];

          JAVA_HOME = pkgs.jdk21.home;
        };
      }
    );
}
