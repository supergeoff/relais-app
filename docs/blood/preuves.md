# Comportements prouvés sans test à leur nom

Les tests et les cas du banc citent les autres numéros. Chaque ligne donne le fichier où le comportement se lit.

- **R-024** L'encodeur et le décodeur arrêtent le programme si un bloc n'a pas la bonne taille, comme l'exception de l'original : ce sont les deux `assert` de `link/wire.blood`. Un test ne peut pas observer un arrêt en Blood, et les appelants n'envoient que des blocs entiers.
- **R-054** Aucun code du noyau ne construit `PhoneMissing` ni `LinkLost` : ils n'y apparaissent que dans leur déclaration et leur nom, dans `link/messages.blood`.
- **R-056** Les alertes n'ont pas de forme écrite : leur type, dans `link/messages.blood`, ne dérive pas `Show`, donc le compilateur refuse de les mettre dans un texte.
- **R-245** La conversion du son arrête le programme sur une longueur impaire, comme l'exception de l'original : ce sont les deux `assert` de `call/sound.blood`. L'appel écarte ces blocs avant (R-215).
