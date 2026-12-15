# GeoTools 35.3

GeoTools is copyright © Open Source Geospatial Foundation (OSGeo), GeoTools
Project Management Committee and other contributors identified in the
[release sources](https://github.com/geotools/geotools/tree/35.3).
The [release POM](https://repo.osgeo.org/repository/release/org/geotools/geotools/35.3/geotools-35.3.pom)
identifies [GNU LGPL 2.1](LGPL-2.1.txt). See the
[project notice](https://github.com/geotools/geotools/blob/35.3/licenses/GeoTools.md)
and the additional file-specific terms below. METS-R distributes these
libraries as unmodified, separate JARs.

## Source archives

The [full release source archive](https://github.com/geotools/geotools/archive/refs/tags/35.3.zip)
includes the build files. OSGeo also publishes the individual module sources.

| Group | Version 35.3 source JARs |
| --- | --- |
| `org.geotools` | [gt-api](https://repo.osgeo.org/repository/release/org/geotools/gt-api/35.3/gt-api-35.3-sources.jar), [gt-epsg-hsql](https://repo.osgeo.org/repository/release/org/geotools/gt-epsg-hsql/35.3/gt-epsg-hsql-35.3-sources.jar), [gt-http](https://repo.osgeo.org/repository/release/org/geotools/gt-http/35.3/gt-http-35.3-sources.jar), [gt-main](https://repo.osgeo.org/repository/release/org/geotools/gt-main/35.3/gt-main-35.3-sources.jar), [gt-metadata](https://repo.osgeo.org/repository/release/org/geotools/gt-metadata/35.3/gt-metadata-35.3-sources.jar), [gt-referencing](https://repo.osgeo.org/repository/release/org/geotools/gt-referencing/35.3/gt-referencing-35.3-sources.jar), [gt-shapefile](https://repo.osgeo.org/repository/release/org/geotools/gt-shapefile/35.3/gt-shapefile-35.3-sources.jar), [gt-xml](https://repo.osgeo.org/repository/release/org/geotools/gt-xml/35.3/gt-xml-35.3-sources.jar) |
| `org.geotools.ogc` | [net.opengis.ows](https://repo.osgeo.org/repository/release/org/geotools/ogc/net.opengis.ows/35.3/net.opengis.ows-35.3-sources.jar), [org.w3.xlink](https://repo.osgeo.org/repository/release/org/geotools/ogc/org.w3.xlink/35.3/org.w3.xlink-35.3-sources.jar) |

## Bundled code

- `gt-main` includes Dennis M. Sosnoski's JiBX code (copyright © 2002–2004)
  in [DateUtil](https://github.com/geotools/geotools/blob/35.3/modules/library/main/src/main/java/org/geotools/feature/type/DateUtil.java).
  See the [BSD notice](components/geotools-35.3/SOSNOSKILICENSE.TXT)
  from [gt-main](https://github.com/geotools/geotools/blob/35.3/modules/library/main/SOSNOSKILICENSE.TXT).
- [GeometrySmoother](https://github.com/geotools/geotools/blob/35.3/modules/library/main/src/main/java/org/geotools/geometry/jts/GeometrySmoother.java)
  in `gt-main` incorporates JAI-tools 1.1.0 code from AbstractSmoother,
  LineSmoother, PolygonSmoother and SmootherControl, copyright © 2010–2011
  Michael Bedward. These portions are under [LGPL 3.0](LGPL-3.0.txt) or later.
  The LGPL 3.0 incorporates [GPL 3.0](GPL-3.0.txt).
- `gt-main` includes JTS code copyright © 2001 Vivid Solutions in WKBConstants,
  WKTReader2 and WKTWriter2 under the LGPL. [WKBReader](https://github.com/geotools/geotools/blob/35.3/modules/library/main/src/main/java/org/geotools/geometry/jts/WKBReader.java)
  is copyright © 2016 Vivid Solutions. All rights reserved. See
  [EPL 2.0](EPL-2.0.txt) and [EDL 1.0](components/jts-core-1.20.0.txt).
- Additional `gt-main` copyrights include © 2008–2012 TOPP (OpenPlans)
  and © 2014–2016 Boundless Spatial. Filter capability classes in `gt-api`
  include © 2001–2004 EXSE, Department of Geography, University of Bonn.
- [BaseUnitFormatter](https://github.com/geotools/geotools/blob/35.3/modules/library/metadata/src/main/java/org/geotools/measure/BaseUnitFormatter.java)
  in `gt-metadata` incorporates code copyright © 2005–2023 Jean-Marie Dautelle,
  Werner Keil and Otavio Santana. See the Units of Measurement Reference
  Implementation [BSD notice under indriya-2.2](components/units-of-measurement.txt).
  Base64 includes code released into the public domain by Rob Harder in 2002.
- `gt-referencing` credits USGS PROJ formulas in its projection classes,
  NOAA Fortran code in GeodeticCalculator and NGA/NASA software in
  EarthGravitationalModel.
- `gt-xml` incorporates code copyright © 2003–2004, 2003–2016 and 2004–2016
  The Apache Software Foundation under the [Apache License 2.0](Apache-2.0.txt)
  in DatatypeConverterInterface, DatatypeConverterImpl, Base64Binary,
  HexBinary, Duration, XsDateFormat, XsDateTimeFormat, XsLocalDateFormat and
  XsTimeFormat.

## Geographic data and schemas

- The International Association of Oil & Gas Producers (IOGP) owns the EPSG
  Geodetic Parameter Dataset. `gt-epsg-hsql` contains dataset version 11.0.31
  as identified by `EPSG.properties` in the JAR's `EPSG.zip`. See the
  [EPSG terms of use](components/geotools-35.3/EPSG.md).
- `gt-api`, `gt-main`, `net.opengis.ows` and `org.w3.xlink` include material
  from the Open Geospatial Consortium. Copyright © 2001, 2003–2009
  [Open Geospatial Consortium, Inc.](https://www.ogc.org/legal/).
  All rights reserved. See the [OGC Software License 1.0](components/geotools-35.3/OGC.md).
- `gt-xml` and `org.w3.xlink` include material from or derived from the W3C
  [XML Schema](https://www.w3.org/TR/2001/REC-xmlschema-1-20010502/),
  [XML namespace](https://www.w3.org/2001/xml.xsd) and
  [XLink](https://www.w3.org/TR/2010/REC-xlink11-20100506/)
  [schema](https://www.w3.org/1999/xlink.xsd). The following
  [short notice](https://www.w3.org/Consortium/Legal/2015/copyright-software-short-notice)
  accompanies those materials.

> Copyright © 2001, 2010 World Wide Web Consortium, (Massachusetts
> Institute of Technology, European Research Consortium for Informatics and
> Mathematics, Keio University, Beihang). All Rights Reserved. This work is
> distributed under the [W3C® Software and Document License](components/geotools-35.3/W3C.md)
> in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even
> the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.

The EPSG, OGC and W3C texts come from the
[GeoTools 35.3 licenses directory](https://github.com/geotools/geotools/tree/35.3/licenses).
GNU publishes the texts of [LGPL 2.1](https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt),
[LGPL 3.0](https://www.gnu.org/licenses/lgpl-3.0.txt) and
[GPL 3.0](https://www.gnu.org/licenses/gpl-3.0.txt).
