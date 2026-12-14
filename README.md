# GitUpdater

Plugin Bukkit 1.8.8 (et lib) qui met à jour d'autres plugins depuis les releases GitHub, via une seule commande pour tous : `/gitupdater <plugin> check|update|hotswap|branch|list|auto|info|token`, ou `/gitupdater all check|update|branch <nom>` pour vérifier, mettre à jour ou changer de branche tous les plugins d'un coup (alias `/gup`, permission `gitupdater.admin`, op par défaut).

## Installation sur le serveur

Copier `GitUpdater-<version>.jar` (`./gradlew build`, jar dans `build/libs/`) dans `plugins/` du serveur.

## Utilisation dans un plugin

`build.gradle` :

```gradle
repositories { maven { url 'https://jitpack.io' } }
dependencies { compileOnly 'com.github.Luclyoko:GitUpdater:1.3.0' }  // 1.0.0 = tag git
```

`plugin.yml` : `depend: [GitUpdater]`

```java
GitUpdater updater = new GitUpdater(this, new UpdaterOptions("https://github.com/user/repo", "MonPlugin_")
        .installDir(new File("plugins/SupUHC/modules")));   // optionnel, défaut: plugins/
updater.start();   // enregistre le plugin dans /gup <nom du plugin>
```

Options (`UpdaterOptions`) : `installDir`, `defaultBranch` (`master`), `releaseTagFormat` (`auto-%s-latest`), `userAgent`.

La config de chaque plugin est dans `plugins/GitUpdater/<nom du plugin>.yml` (le `name` du `plugin.yml`), tout au même endroit : branche, auto-update, intervalle en secondes, dernier commit, token.

Au démarrage, `start()` vérifie le setup et la console renvoie vers la section ci-dessous correspondant au problème.

## Hotswap (fix en pleine partie)

`/gup <plugin> hotswap` (ou `/gup hotswap <plugin>`) télécharge la dernière version comme `update`, puis remplace à chaud le bytecode des classes modifiées (`Instrumentation#redefineClasses`) : pas de redémarrage, l'état est conservé (objets, champs statiques, rôles, cooldowns...). Le jar est aussi installé sur disque pour le prochain redémarrage.

Installation, une seule fois : au premier démarrage GitUpdater écrit `plugins/GitUpdater/agent.jar`, puis ajouter l'agent en tête des flags de `start.sh` et redémarrer :

```bash
FLAGS="-javaagent:plugins/GitUpdater/agent.jar -XX:+UseG1GC ..."
```

L'agent est un jar à part : le jar du plugin passé en `-javaagent` irait dans le classpath système et Bukkit refuserait de charger GitUpdater. Le fichier doit exister avant d'ajouter le flag, sinon la JVM ne démarre pas.

Seul le **corps des méthodes** peut changer. Le hotswap est refusé en entier (rien n'est modifié en jeu, la raison s'affiche) si le nouveau jar :
- ajoute ou supprime un champ, une méthode, une constante d'enum, change une signature, des modificateurs, la classe parente ou les interfaces ;
- ajoute ou déplace une **lambda** (javac numérote `lambda$methode$N`, la numérotation se décale) : piège le plus fréquent ;
- ajoute une classe, y compris une classe anonyme (`new BukkitRunnable() {...}`) : le classloader garde l'ancien jar ouvert et ne la trouverait jamais.

Les initialiseurs statiques ne sont pas réexécutés. Les classes modifiées pas encore chargées sont chargées (sans initialisation) puis redéfinies, sinon elles viendraient de l'ancien jar resté ouvert. Le tout passe en un seul appel : soit tout est appliqué, soit rien.

La comparaison se fait avec le bytecode réellement chargé (gardé en mémoire avant la première installation), donc un hotswap reste possible après un `update` classique, une mise à jour auto ou un hotswap refusé : corriger, pousser, relancer `hotswap`. Prévu pour Linux (le jar remplacé reste lisible par le classloader, qui garde l'ancien fichier ouvert) ; sous Windows le jar ouvert ne peut pas être remplacé.

## Configuration GitHub Actions

L'updater télécharge le jar depuis une release GitHub taguée `auto-<branche>-latest` (format réglable avec `releaseTagFormat`), et vérifie que le workflow du commit est terminé avec succès. Il faut donc un workflow qui construit le jar et met à jour cette release à chaque push, dans `.github/workflows/auto-release.yml` du plugin (basé sur celui d'AigriUHC) :

```yaml
name: Auto Build and Release

# Déclenche le workflow à chaque push sur ces branches
on:
  push:
    branches:
      - main
      - master
      - develop

# Permissions nécessaires pour créer des releases
permissions:
  contents: write

jobs:
  build-and-release:
    name: Build et Release Automatique
    runs-on: ubuntu-latest

    steps:
      - name: Checkout code
        uses: actions/checkout@v4

      - name: Setup JDK 8
        uses: actions/setup-java@v4
        with:
          java-version: '8'
          distribution: 'temurin'
          cache: 'gradle'

      - name: Make gradlew executable
        run: chmod +x gradlew

      - name: Build with Gradle
        run: ./gradlew clean build -x test --no-daemon

      - name: Get build info
        id: info
        run: |
          echo "sha_short=$(git rev-parse --short HEAD)" >> $GITHUB_OUTPUT
          echo "branch=${GITHUB_REF#refs/heads/}" >> $GITHUB_OUTPUT
          echo "date=$(date +'%Y-%m-%d_%H-%M')" >> $GITHUB_OUTPUT

      # Repli de l'updater si la release est absente (token requis)
      - name: Upload Build Artifact
        uses: actions/upload-artifact@v4
        with:
          name: MonPlugin-jar
          path: build/libs/*.jar
          retention-days: 90

      - name: Create/Update Release
        uses: softprops/action-gh-release@v1
        with:
          tag_name: auto-${{ steps.info.outputs.branch }}-latest
          target_commitish: ${{ github.sha }}
          name: "[${{ steps.info.outputs.branch }}] Build ${{ steps.info.outputs.sha_short }}"
          body: |
            Release automatique, branche `${{ steps.info.outputs.branch }}`, commit `${{ steps.info.outputs.sha_short }}`, ${{ steps.info.outputs.date }}.

            Installation sur le serveur : `/gup <plugin> check` puis `/gup <plugin> update`.

            ${{ github.event.head_commit.message }}
          files: |
            build/libs/*.jar
          draft: false
          prerelease: false
        env:
          GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}

      # Historique : une prerelease par build, les 20 dernières sont gardées par branche
      - name: Create build history release
        env:
          GH_TOKEN: ${{ secrets.GITHUB_TOKEN }}
        run: |
          BRANCH="${{ steps.info.outputs.branch }}"
          gh release create "${BRANCH}-build-${{ github.run_number }}" build/libs/*.jar \
            --target "$GITHUB_SHA" \
            --title "[${BRANCH}] Build #${{ github.run_number }} (${{ steps.info.outputs.sha_short }})" \
            --notes "Build #${{ github.run_number }}, commit ${GITHUB_SHA}" \
            --prerelease
          gh release list --limit 1000 --json tagName,createdAt \
            --jq "[.[] | select(.tagName | startswith(\"${BRANCH}-build-\"))] | sort_by(.createdAt) | reverse | .[20:] | .[].tagName" \
            | while read -r OLD; do gh release delete "$OLD" --cleanup-tag --yes; done
```

Points importants :
- Le tag doit correspondre à `releaseTagFormat` (par défaut `auto-%s-latest`, `%s` = nom de la branche).
- `target_commitish: ${{ github.sha }}` : l'updater compare le commit de la release au dernier commit de la branche et ignore la release s'ils diffèrent (build en cours ou périmé), puis retombe sur les artifacts Actions de la même branche. Sans cette ligne la release est rattachée au nom de la branche et non au commit.
- Le jar doit être dans `build/libs/`. Les jars `*sources*` et `*javadoc*` sont ignorés par l'updater.
- `permissions: contents: write` est obligatoire pour que `GITHUB_TOKEN` puisse créer la release.
- Le dernier step crée une release par build (tag `<branche>-build-<numéro du run>`), marquée **prerelease** pour ne pas encombrer la page des releases, et supprime les plus anciennes au-delà de 20 par branche (`.[20:]`). Les supprimer avec `--cleanup-tag` retire aussi leur tag. Changer `20` pour garder plus ou moins d'historique.
- Ces releases de build ne sont jamais réécrites : l'updater prend en priorité celle dont la cible est le commit à installer, ce qui garantit que le jar correspond au commit. `auto-<branche>-latest`, réécrite à chaque push, ne sert qu'en repli. L'updater attend aussi que **tous** les workflows du commit soient terminés avant de télécharger.
- Adapter `name: MonPlugin-jar`, la liste des branches et le chemin du jar (`build/libs/*.jar`).
- Gradle 9 exige Java 17 pour tourner : mettre `java-version: '17'` et fixer la cible avec `options.release = 8` dans `build.gradle`. Gradle 8.x tourne sur JDK 8.

## Résolution de problèmes

### URL du depot

L'URL passée à `UpdaterOptions` doit être de la forme `https://github.com/<utilisateur>/<depot>`. Corriger dans le code du plugin.

### Dossier d'installation

Le dossier de `.installDir(...)` doit exister (ou être créable) et être accessible en écriture par le serveur. Le jar installé s'appelle `<prefixe><branche>.jar`, les anciens jars avec ce préfixe sont supprimés.

### Depot prive et token

Erreur 404 / 401 / 403 : la branche n'existe pas, le dépôt est privé, le token est invalide ou la limite de 60 requêtes/h sans token est atteinte.

1. Vérifier la branche : `/gup <plugin> list`, puis `/gup <plugin> branch <nom>`.
2. Pour un dépôt privé, créer un token **limité à ce seul dépôt** (fine-grained) :
   https://github.com/settings/personal-access-tokens/new
   - *Repository access* > **Only select repositories** > choisir uniquement le dépôt du plugin.
   - *Repository permissions* : **Contents: Read-only** (releases et branches) et **Actions: Read-only** (état du build et artifacts). *Metadata: Read-only* est ajouté automatiquement.
   - Ne pas utiliser un token *classic* avec le scope `repo` : il donne accès à tous tes dépôts.
3. Copier le token (`github_pat_...`) puis le donner : `/gup <plugin> token <token>` ou `github-token` dans `plugins/GitUpdater/<nom du plugin>.yml`.
4. Tester : `/gup <plugin> check`.

### Release par branche

Aucune release `auto-<branche>-latest` n'a été trouvée : le workflow décrit dans [Configuration GitHub Actions](#configuration-github-actions) n'est pas en place, n'a pas encore tourné pour cette branche, ou a échoué. Sans elle l'updater retombe sur les artifacts Actions de la même branche (token requis), jamais sur le jar d'une autre branche, mais le setup reste incomplet.
