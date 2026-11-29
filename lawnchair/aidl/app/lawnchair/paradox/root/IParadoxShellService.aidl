package app.lawnchair.paradox.root;

interface IParadoxShellService {
    void destroy() = 16777114;
    int getUid() = 1;
    String[] execCommand(String command) = 2;
}
