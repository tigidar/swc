{
  description = "swc demo — a live ISO (USB stick or VM) that runs the swc suite from RAM, for testing only";

  # The OS and the swc build share one nixpkgs: the one in swc's flake.lock
  # (swc's two-phase Mill build is bound to the Mill of that pin).
  # `make` overrides `swc` with the checkout one directory up, so a local edit
  # is built without a commit. Without the override, nix reads github:tigidar/swc.
  inputs = {
    swc.url = "github:tigidar/swc";
    nixpkgs.follows = "swc/nixpkgs";
  };

  outputs = { self, nixpkgs, swc }:
    let
      system = "x86_64-linux";
      lib = nixpkgs.lib;

      # The full suite: compositor, swcmsg (IPC client), strut (panel), agentui.
      swcPkgs = {
        compositor = swc.packages.${system}.default;
        swcmsg = swc.packages.${system}.swcmsg;
        strut = swc.packages.${system}.strut;
        agentui = swc.packages.${system}.agentui;
      };

      demo = lib.nixosSystem {
        inherit system;
        specialArgs = { inherit swcPkgs; };
        modules = [
          swc.nixosModules.desktopConfig
          ./nix/session.nix
          ./nix/iso.nix
        ];
      };
    in
    {
      nixosConfigurations.demo = demo;

      packages.${system} = {
        iso = demo.config.system.build.isoImage;
        default = self.packages.${system}.iso;
      };
    };
}
