package hexacloud.core.utils.common;

import static org.junit.jupiter.api.Assertions.*;

import hexacloud.core.server.route.RouteController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

public class PathUtilsTest {

    @SuppressWarnings("unchecked")
    private static List<Class<?>> invokeTryLoadClass(String className, Class<?> interfaceClass, String basePackage)
            throws Exception {
        Method method = PathUtils.class.getDeclaredMethod(
                "tryLoadClass", String.class, Class.class, List.class, String.class);
        method.setAccessible(true);
        List<Class<?>> found = new ArrayList<>();
        method.invoke(null, className, interfaceClass, found, basePackage);
        return found;
    }

    @Test
    public void testFindResourcesDirReturnsDirectoryOrNull() {
        File dir = PathUtils.findResourcesDir();
        assertTrue(dir == null || dir.isDirectory());
        if (dir != null) {
            assertTrue(dir.getName().equals("resources") || dir.getPath().endsWith("src/main/resources"));
        }
    }

    @Test
    public void testGetAppBasePackageNeverReturnsNull() {
        String basePackage = PathUtils.getAppBasePackage();
        assertNotNull(basePackage);
    }

    @Test
    public void testTryLoadClassFiltersInterfacesAbstractsAndPackages() throws Exception {
        List<Class<?>> found = invokeTryLoadClass(
                "hexacloud.infra.gateway.TestScanController", RouteController.class, "");
        assertEquals(List.of(Class.forName("hexacloud.infra.gateway.TestScanController")), found);

        assertTrue(invokeTryLoadClass(RouteController.class.getName(), RouteController.class, "").isEmpty());
        assertTrue(invokeTryLoadClass("java.lang.String", RouteController.class, "").isEmpty());
        assertTrue(invokeTryLoadClass("does.not.Exist", RouteController.class, "").isEmpty());
        assertTrue(invokeTryLoadClass("java.lang.String", RouteController.class, "org.example").isEmpty());
    }

    @Test
    public void testPrivateDirectoryScanLoadsImplementationAndSkipsIgnoredDirectories(@TempDir Path tempDir)
            throws Exception {
        Path classFile = Path.of("target/test-classes/hexacloud/infra/gateway/TestScanController.class");
        assertTrue(Files.isRegularFile(classFile), "Compiled test class must exist: " + classFile);

        Path packageDir = tempDir.resolve("hexacloud/infra/gateway");
        Files.createDirectories(packageDir);
        Files.copy(classFile, packageDir.resolve("TestScanController.class"));

        // Ignored directories must not be traversed.
        Path ignored = tempDir.resolve("target/hexacloud/infra/gateway");
        Files.createDirectories(ignored);
        Files.copy(classFile, ignored.resolve("IgnoredController.class"));

        Method method = PathUtils.class.getDeclaredMethod(
                "scanDirectoryForClasses", File.class, String.class, Class.class, List.class, String.class);
        method.setAccessible(true);
        List<Class<?>> found = new ArrayList<>();
        method.invoke(null, tempDir.toFile(), "", RouteController.class, found, "");

        assertEquals(1, found.size());
        assertEquals("hexacloud.infra.gateway.TestScanController", found.get(0).getName());
    }

    @Test
    public void testPrivateJarScanLoadsImplementation(@TempDir Path tempDir) throws Exception {
        Path classFile = Path.of("target/test-classes/hexacloud/infra/gateway/TestScanController.class");
        assertTrue(Files.isRegularFile(classFile));
        Path jarPath = tempDir.resolve("scan-test.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jarPath.toFile()))) {
            out.putNextEntry(new JarEntry("hexacloud/infra/gateway/TestScanController.class"));
            out.write(Files.readAllBytes(classFile));
            out.closeEntry();
            out.putNextEntry(new JarEntry("meta/readme.txt"));
            out.write("ignored".getBytes());
            out.closeEntry();
        }

        Method method = PathUtils.class.getDeclaredMethod(
                "scanJarForClasses", File.class, Class.class, List.class, String.class);
        method.setAccessible(true);
        List<Class<?>> found = new ArrayList<>();
        method.invoke(null, jarPath.toFile(), RouteController.class, found, "");

        assertEquals(1, found.size());
        assertEquals("hexacloud.infra.gateway.TestScanController", found.get(0).getName());
    }

    @Test
    public void testScanClasspathFindsImplementationsFromDirectoryAndJar(@TempDir Path tempDir) throws Exception {
        Path classFile = Path.of("target/test-classes/hexacloud/infra/gateway/TestScanController.class");
        assertTrue(Files.isRegularFile(classFile));

        Path classesDir = tempDir.resolve("classes");
        Path packageDir = classesDir.resolve("hexacloud/infra/gateway");
        Files.createDirectories(packageDir);
        Files.copy(classFile, packageDir.resolve("TestScanController.class"));

        Path jarPath = tempDir.resolve("scan.jar");
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jarPath.toFile()))) {
            out.putNextEntry(new JarEntry("hexacloud/infra/gateway/TestScanController.class"));
            out.write(Files.readAllBytes(classFile));
            out.closeEntry();
        }

        String previous = System.getProperty("java.class.path");
        try {
            System.setProperty("java.class.path",
                    classesDir + File.pathSeparator + jarPath + File.pathSeparator + tempDir.resolve("missing"));
            List<Class<?>> implementations = PathUtils.scanClasspathForImplementations(RouteController.class);
            assertEquals(2, implementations.size(), "Directory and jar entries are both scanned");
            assertTrue(implementations.contains(
                    Class.forName("hexacloud.infra.gateway.TestScanController")));
            assertFalse(implementations.contains(RouteController.class));
        } finally {
            if (previous == null) {
                System.clearProperty("java.class.path");
            } else {
                System.setProperty("java.class.path", previous);
            }
        }
    }
}
